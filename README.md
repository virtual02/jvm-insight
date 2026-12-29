# JVM Insight

Java 运行时观测台。分四级往上长：L1 接口耗时 → L2 单次请求调用树 → L3 线程与并发 → L4 JVM 内部。
当前仓库完成 **L1**：一个 Spring Boot 应用把每个接口的真实耗时按秒聚合成时间轴，实时推到看板。

![L1 看板：60 秒窗口 22387 请求 / 373 req/s / P95 125ms / 错误率 2.92%](docs/l1-dashboard.png)

不是"接一个 Actuator 就完事"：分位数用桶内原始样本排序求得而不是估个均值，失败请求单独计数，
秒级窗口用固定长度的环形缓冲原地复用，不需要任何清理任务。

## 能力一览

| 能力 | 实现位置 | 说明 |
| --- | --- | --- |
| 接口耗时采集 | `observe/ApiTimingAspect` | AOP 拦截 `demo` 包下的 REST 方法；抛异常与返回 5xx 都记失败，业务响应不被改写 |
| 秒级窗口 | `observe/MetricsStore` | 60 个桶按 `秒 % 60` 落位，写入时发现桶属于别的秒就地清零复用 |
| 分位数 | `observe/MetricsStore` | 每桶保留原始耗时（默认上限 2000/秒），排序取 P95；超限后标记 `p95Exact=false` |
| 路由维度 | `observe/MetricsStore` | 按 `方法 + 路径模板` 聚合，取 `HandlerMapping.BEST_MATCHING_PATTERN` 避免路径参数炸开基数 |
| 实时推送 | `observe/ObserveController` | `/observe/stream` 以 SSE 每 1 秒推一整帧快照，前端不轮询 |
| 看板 | `static/dashboard.html` | 4 个 KPI、每秒请求数、耗时分布、慢接口 Top、路由明细；ECharts 本地化，无外网依赖 |
| 造流量 | `scripts/LoadGen.java` | JDK 21 单文件直接运行，四条接口按权重混合，统计成功/失败与吞吐 |

## 起服务

需要 JDK 21 与 Maven 3.9+（compiler 插件要 3.6.3 以上，老版本 Maven 会在编译期直接报错）。

```powershell
mvn -s .tools\settings.xml package
java -jar target\jvm-insight-0.1.0.jar
```

`.tools\settings.xml` 只做一件事：把中央仓库指到阿里云镜像，不改你的全局 `~/.m2/settings.xml`。

```powershell
# 造一段真实流量（12 个线程，跑 60 秒）
java scripts\LoadGen.java http://127.0.0.1:9600 12 60

# 看板
#   http://127.0.0.1:9600/dashboard.html
# 只要一帧快照（无 SSE，适合截图/脚本）
#   http://127.0.0.1:9600/dashboard.html?static=1
curl.exe http://127.0.0.1:9600/observe/series
```

被测接口：`/api/fast`（约 2ms）、`/api/normal`（约 25ms）、`/api/slow`（约 130ms）、
`/api/flaky`（30% 返回 503）、`/api/work?ms=300`（指定耗时）。耗时来自真实的 SHA-256 计算 + 等待，
不是纯 sleep。

## 实测

12 线程、65 秒混合压测（`LoadGen` 权重：fast 40%、normal 35%、slow 15%、flaky 10%）：

| 指标 | 实测值 | 说明 |
| --- | --- | --- |
| 总请求 | 25751 | 成功 24996 / 失败 755 |
| 吞吐 | 396.2 req/s | 客户端口径 |
| 失败率 | 2.93% | flaky 权重 10% × 失败概率 30% = 期望 3%，实测偏差 0.07 个百分点 |
| 看板窗口 | 22387 请求 / 60s | 与吞吐 373 req/s 自洽 |
| 延迟 | P95 125ms / 平均 29.5ms | 慢接口 P95 137ms，快接口 P95 2ms |

失败率这一行是整条链路的自检：请求权重、5xx 判定、分母口径任何一处错了，2.93% 都不会落在 3% 附近。

## 测试

```powershell
mvn -s .tools\settings.xml test
```

4 个用例覆盖：窗口计数与 P95、失败单独计数与错误率、路由按 P95 降序、样本超限后降级为近似。

## 目录

```
src/main/java/com/cjt/jvminsight/
  JvmInsightApplication.java    启动类
  demo/DemoController.java      被测业务接口（四条固定 + 一条可指定耗时）
  demo/WorkService.java         真实负载：SHA-256 + 等待
  observe/ApiTimingAspect.java  耗时切面
  observe/MetricsStore.java     秒级环形缓冲、分位、路由聚合
  observe/ObserveController.java 快照 / SSE / 状态
src/main/resources/static/
  dashboard.html                单页看板
  vendor/echarts.min.js         本地 ECharts 5.5.1
scripts/LoadGen.java            压测脚本（单文件源码）
docs/design.md                  设计与取舍
```

## 已知边界

- **路由维度是自进程启动累计**，只有窗口内的秒级时间轴才按 60 秒滚动；看板上已标注，避免把两条口径当同一件事。
- **样本超上限后 P95 是采样估计**：每桶最多保留 2000 个原始耗时，超出的只累加计数，页头会显示"样本超限，采样估计"。
- **数据在进程内存**，多实例各自为政，不做跨实例聚合。这一点和 L4 的 Agent 化是同一个话题：真要跨实例，得先有 collector。

## 路线

| 级别 | 内容 | 状态 |
| --- | --- | --- |
| L1 | 接口耗时看板（AOP + 秒级环形缓冲 + SSE） | 已完成 |
| L2 | 单次请求调用树（traceId + 方法级埋点 → 树状耗时图） | 待做 |
| L3 | 线程与并发面板（线程池活跃度、队列积压、拒绝数、长阻塞） | 待做 |
| L4 | JVM 内部（Java Agent + 栈采样 + 折叠栈火焰图 + GC/堆曲线） | 待做 |
