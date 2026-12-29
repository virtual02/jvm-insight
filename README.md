# JVM Insight

Java 运行时观测台。分四级往上长：L1 接口耗时 → L2 单次请求调用树 → L3 线程与并发 → L4 JVM 内部。
当前仓库完成 **L1 + L2**：应用把每个接口的真实耗时按秒聚合成时间轴，并把最近若干次请求展开成方法级调用树，实时推到看板。

![看板：60 秒窗口 19535 请求 / P95 126ms / 错误率 2.9%；下方为最近一次请求的调用树](docs/l2-dashboard.png)

不是"接一个 Actuator 就完事"：

- 分位数用桶内原始样本排序求得，不是估个均值；
- 失败请求单独计数，5xx 也算失败；
- 秒级窗口用定长环形缓冲原地复用，不需要清理任务；
- 调用树由自研 traceId + 方法级埋点折叠而来，前端按深度缩进渲染，同一份数据再压平成"折叠栈"——那是 L4 火焰图的输入格式。

## 能力一览

| 能力 | 实现位置 | 说明 |
| --- | --- | --- |
| 接口耗时采集 | `observe/ApiTimingAspect` | AOP 拦截 `demo` 包下的 REST 方法；抛异常与返回 5xx 都记失败，业务响应不被改写 |
| 秒级窗口 | `observe/MetricsStore` | 60 个桶按 `秒 % 60` 落位，写入时发现桶属于别的秒就地清零复用 |
| 分位数 | `observe/MetricsStore` | 每桶保留原始耗时（默认上限 2000/秒），排序取 P95；超限后标记 `p95Exact=false` |
| 路由维度 | `observe/MetricsStore` | 按 `方法 + 路径模板` 聚合，取 `HandlerMapping.BEST_MATCHING_PATTERN` 避免路径参数炸开基数 |
| traceId | `trace/TraceContext` | 每个请求一个 ID，写进响应头 `X-Trace-Id`，可凭它回查调用树 |
| 方法级埋点 | `trace/TraceAspect` + `@Trace` | 进入记 (名字, 深度, 时间)，退出补时长；未采集上下文时零开销放行 |
| 调用树折叠 | `trace/TraceTree` | 靠深度单调性一次线性扫描还原父子，`self = total - 子节点之和` |
| 折叠栈 | `trace/TraceTree#foldedStacks` | root-to-leaf 拼成 `a;b;c 毫秒`，火焰图直接可用 |
| 实时推送 | `observe/ObserveController` | `/observe/stream` 以 SSE 每 1 秒推一整帧快照，前端不轮询 |
| 看板 | `static/dashboard.html` | 4 个 KPI、每秒请求数、耗时分布、慢接口 Top、路由明细、调用树；ECharts 本地化 |
| 造流量 | `scripts/LoadGen.java` | JDK 21 单文件直接运行，四条接口按权重混合，统计成功/失败与吞吐 |

## 一次请求在树里长什么样

```
GET /api/normal                     20.49 ms   self 0.02   100%
├─ WorkService.payload             <0.01 ms   self <0.01   内存取载荷
├─ WorkService.digest               0.35 ms   self 0.35   CPU：SHA-256 ×8
├─ WorkService.verify               0.05 ms   self <0.01
│   └─ ChecksumService.sum          0.05 ms   self 0.05   嵌套一层（跨 Bean 才有）
└─ WorkService.settle              20.06 ms   self 20.06  ★ 热点：等外部依赖
```

`/api/slow` 的同一棵树里，`digest` 会涨到 27ms、`settle` 到 134ms——看板上"慢在等待，不在计算"这个结论是树直接给出的，不是猜的。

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

# 观测面接口
curl.exe http://127.0.0.1:9600/observe/series                   # 耗时快照
curl.exe http://127.0.0.1:9600/observe/traces?limit=5           # 最近 5 次请求的树摘要
curl.exe http://127.0.0.1:9600/observe/traces/jvm-0000000001    # 单条树的全文 + 折叠栈
curl.exe -D - http://127.0.0.1:9600/api/slow                    # 响应头里带 X-Trace-Id
```

被测接口：`/api/fast`（约 2ms）、`/api/normal`（约 25ms）、`/api/slow`（约 130ms）、
`/api/flaky`（30% 返回 503）、`/api/work?ms=300`（指定耗时）。耗时来自真实的 SHA-256 计算 + 等待，
不是纯 sleep。

## 实测

12 线程、60 秒混合压测（`LoadGen` 权重：fast 40%、normal 35%、slow 15%、flaky 10%）：

| 指标 | 实测值 | 说明 |
| --- | --- | --- |
| 客户端请求 | 24053（成功 23324 / 失败 729） | 吞吐 400.9 req/s |
| 失败率 | 3.03% | flaky 权重 10% × 失败概率 30% = 期望 3%，偏差 0.03 个百分点 |
| 看板窗口 | 19535 请求 / P95 126ms / 错误率 2.90% | 见截图（窗口含压测前的预热秒，故吞吐低于客户端口径） |
| 调用树 | 每次请求 6 个节点 | `sum(self)` 与根节点总时长差 0.05ms 以内，时间没有被重复计算 |
| 单元测试 | 10 个用例 | 窗口/P95/失败计数/路由排序/降级 + 树折叠/self 归因/折叠栈/上限/环形存储 |

失败率这一行是整条链路的自检：请求权重、5xx 判定、分母口径任何一处错了，3.03% 都不会落在 3% 附近。

## 测试

```powershell
mvn -s .tools\settings.xml test
```

| 用例组 | 覆盖 |
| --- | --- |
| `MetricsStoreTest` | 窗口计数与 P95、失败单独计数与错误率、路由按 P95 降序、样本超限后降级为近似 |
| `TraceTreeTest` | 父子还原与 self 归因、异常节点标记、折叠栈格式、单请求节点上限截断 |
| `TraceStoreTest` | 定长环形只保留最近 N 条、按 traceId 查回、关闭采样时不落盘 |

## 目录

```
src/main/java/com/cjt/jvminsight/
  JvmInsightApplication.java      启动类
  demo/DemoController.java        被测业务接口（编排：取载荷 → 主算 → 校验 → 等待）
  demo/WorkService.java           业务负载：真实 SHA-256 + 等待，方法带 @Trace
  demo/ChecksumService.java       二级校验（跨 Bean 才有嵌套节点）
  observe/ApiTimingAspect.java    耗时切面 + 调用树根节点 + X-Trace-Id
  observe/MetricsStore.java       秒级环形缓冲、分位、路由聚合
  observe/ObserveController.java  快照 / 调用树 / SSE / 状态
  trace/Trace.java                @Trace 注解
  trace/TraceContext.java         单请求采集上下文（ThreadLocal）
  trace/TraceAspect.java          埋点切面
  trace/TraceTree.java            折叠成树 + 折叠栈
  trace/TraceStore.java           最近 N 条调用树
src/main/resources/static/
  dashboard.html                  单页看板（含调用树面板）
  vendor/echarts.min.js           本地 ECharts 5.5.1
scripts/LoadGen.java              压测脚本（单文件源码）
docs/design.md                    设计与取舍
docs/l1-dashboard.png             L1 验收截图
docs/l2-dashboard.png             L1+L2 验收截图
```

## 已知边界

- **同类内部调用不产生节点**：`this.xxx()` 不经过 Spring 代理，`@Trace` 静默失效。这是 L2 最容易踩的坑，所以编排放在 Controller、校验拆成独立 Bean。
- **trace 不跨线程**：`ThreadLocal` 只在请求线程里。线程池 / `@Async` / 响应式链路会断链，需要显式传递上下文，L3 会正面处理这件事。
- **单请求最多 512 个节点**：超出后只走业务不记账，响应里标 `truncated`。
- **路由维度是自进程启动累计**，只有窗口内的秒级时间轴才按 60 秒滚动；看板上已标注。
- **样本超上限后 P95 是采样估计**：每桶最多保留 2000 个原始耗时，页头会显示"样本超限，采样估计"。
- **数据在进程内存**，多实例各自为政。跨实例聚合要 collector，这也是 L4 Agent 化要面对的前提。

## 路线

| 级别 | 内容 | 状态 |
| --- | --- | --- |
| L1 | 接口耗时看板（AOP + 秒级环形缓冲 + SSE） | 已完成 |
| L2 | 单次请求调用树（traceId + 方法级埋点 → 树 + 折叠栈） | 已完成 |
| L3 | 线程与并发面板（线程池活跃度、队列积压、拒绝数、长阻塞） | 待做 |
| L4 | JVM 内部（Java Agent + 栈采样 + 火焰图 + GC/堆曲线） | 待做 |
