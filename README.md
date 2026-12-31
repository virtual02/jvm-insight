# JVM Insight

Java 运行时观测台。分四级往上长：L1 接口耗时 → L2 单次请求调用树 → L3 线程与并发 → L4 JVM 内部。
当前仓库完成 **L1 + L2 + L3**：应用把每个接口的真实耗时按秒聚合成时间轴，把最近若干次请求展开成方法级调用树，
并持续采样线程池与线程栈顶，实时推到看板。

![看板：60 秒窗口 18466 请求 / P95 125ms / 错误率 2.97%；中层为调用树，底部为线程与并发面板（池 8/8、队列 27/32、拒绝累计 1228）](docs/l3-dashboard.png)

不是"接一个 Actuator 就完事"：

- 分位数用桶内原始样本排序求得，不是估个均值；
- 失败请求单独计数，5xx 也算失败；
- 秒级窗口用定长环形缓冲原地复用，不需要清理任务；
- 调用树由自研 traceId + 方法级埋点折叠而来，前端按深度缩进渲染，同一份数据再压平成"折叠栈"——那是 L4 火焰图的输入格式；
- 线程池是**有界**的（8 线程 + 32 队列），拒绝是显式信号（429 + `Retry-After`），不是等内存涨到 OOM；
- 线程视图不是只报一个"活跃线程数"，而是把"排队等了多久、拒绝了多少、峰值用了几个、谁的栈顶卡住不动"分开量。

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
| 有界业务线程池 | `concurrency/AsyncWorkService` | `core=max=8`、`ArrayBlockingQueue(32)`、满了计数并抛 `RejectedExecutionException`；`/api/async` 转成 429 |
| 排队等待时长 | `concurrency/AsyncWorkService` | 提交与开跑各记一次时间，4096 长环形存等待时长，求平均与 P95——队列长不长要看等多久，不是看积压个数 |
| 线程栈顶采样 | `concurrency/ThreadSampler` | 每 500ms 一次 `Thread.getAllStackTraces()`（safepoint 采样，不依赖 Agent），按线程记住"栈顶 + 起始时间"算停留 |
| 并发时序 | `concurrency/ConcurrencyStore` | 每秒落一个 (活跃, 积压, 完成增量, 拒绝增量) 到 60 格环 |
| 实时推送 | `observe/ObserveController` | `/observe/stream` 以 SSE 每 1 秒推一整帧快照，前端不轮询 |
| 看板 | `static/dashboard.html` | 4 个 KPI、每秒请求数、耗时分布、慢接口 Top、路由明细、调用树、线程与并发面板；ECharts 本地化 |
| 造流量 | `scripts/LoadGen.java` | JDK 21 单文件直接运行，五条接口按权重混合，统计成功/失败与吞吐 |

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

## 线程与并发面板在量什么

队列打满时，只报"活跃线程 8"和报"活跃 8/8 + 积压 27/32 + 排队 P95 399ms + 拒绝 1228"是两件事：前者看着正常，后者说明**请求已经在门口被挡回去了**。面板把四样东西并排摆出来：

| 看板指标 | 来源 | 为什么必须单独量 |
| --- | --- | --- |
| 活跃 / 容量、队列积压 | `ThreadPoolExecutor` 直读 | 判断池子是不是"看起来忙"和"真的满" |
| 排队 P95 | submit→开跑的等待时长环形缓冲 | 积压 10 个可能没事，积压 10 个每个都等 400ms 就是事故 |
| 拒绝累计 | `RejectedExecutionHandler` 计数 | 无界队列永远不会拒绝，代价是把故障推进内存；有界就必须承认拒绝 |
| 长阻塞线程 | 栈顶停留 ≥1s 且状态为池线程执行中 / `BLOCKED` | 平均耗时看不出"某个线程卡在一个帧上十秒" |

线程表的"停留"是**同一栈顶连续出现的时长**（每 500ms 采一次，栈顶一变就重新计时）。它有两种合理解读，看板上都照实显示：
池线程连续跑 1.2 秒的任务，中间几乎不回到 `getTask`，停留会一路累加到十几秒——这是"连续在干活"；
而状态是 `BLOCKED` 且停留很久，才是"被人锁住了"（只有这种标红）。

## 起服务

需要 JDK 21 与 Maven 3.9+（compiler 插件要 3.6.3 以上，老版本 Maven 会在编译期直接报错）。

```powershell
mvn -s .tools\settings.xml package
java -jar target\jvm-insight-0.1.0.jar
```

`.tools/settings.xml` 只做一件事：把中央仓库指到阿里云镜像，不改你的全局 `~/.m2/settings.xml`。

```powershell
# 造一段真实流量（12 个线程，跑 70 秒）
java scripts\LoadGen.java http://127.0.0.1:9600 12 70

# 额外制造一次队列打满：48 个任务 × 1500ms，池满后返回 429
curl.exe -i "http://127.0.0.1:9600/api/async?tasks=48&ms=1500"

# 看板
#   http://127.0.0.1:9600/dashboard.html
# 只要一帧快照（无 SSE，适合截图/脚本）
#   http://127.0.0.1:9600/dashboard.html?static=1

# 观测面接口
curl.exe http://127.0.0.1:9600/observe/series                   # 耗时快照
curl.exe http://127.0.0.1:9600/observe/traces?limit=5           # 最近 5 次请求的树摘要
curl.exe http://127.0.0.1:9600/observe/traces/jvm-0000000001    # 单条树的全文 + 折叠栈
curl.exe http://127.0.0.1:9600/observe/concurrency              # 池 + 每秒时序 + 线程状态 + 栈顶榜
curl.exe -D - http://127.0.0.1:9600/api/slow                    # 响应头里带 X-Trace-Id
```

被测接口：`/api/fast`（约 2ms）、`/api/normal`（约 25ms）、`/api/slow`（约 130ms）、
`/api/flaky`（30% 返回 503）、`/api/work?ms=300`（指定耗时）、`/api/async?tasks=&ms=`（投进有界池，满则 429）。
耗时来自真实的 SHA-256 计算 + 等待，不是纯 sleep。

## 实测

12 线程、70 秒混合压测（`LoadGen` 权重：fast 37%、normal 30%、slow 15%、flaky 10%、async 8%）：

| 指标 | 实测值 | 说明 |
| --- | --- | --- |
| 客户端请求 | 29754（成功 28841 / 失败 913） | 吞吐 425.1 req/s |
| 失败率 | 3.07% | flaky 权重 10% × 失败概率 30% = 期望 3%；async 的 429 记成功（背压不是故障） |
| 看板窗口 | 18466 请求 / P95 125ms / 错误率 2.97% | 见截图（窗口含压测前的预热秒，故吞吐 307.77 req/s 低于客户端口径） |
| 调用树 | 每次请求 6 个节点 | `sum(self)` 与根节点总时长差 0.05ms 以内，时间没有被重复计算 |
| 线程池 | 活跃 8/8、队列 27/32、拒绝 1228、完成 12120 | 连续 3 次 48×1500ms 突发全部 429，压力退去后池回到空闲 |
| 排队 P95 | 399.48 ms | 池满期间单个任务的等待时长，比"积压个数"更能说明伤害 |
| 单元测试 | 14 个用例 | 窗口/P95/失败计数/路由排序/降级 + 树折叠/self 归因/折叠栈/上限/环形存储 + 池计数与拒绝/排队 P95 + 栈顶停留与排序 |

失败率这一行是整条链路的自检：请求权重、5xx 判定、分母口径任何一处错了，3.07% 都不会落在 3% 附近。

## 测试

```powershell
mvn -s .tools\settings.xml test
```

| 用例组 | 覆盖 |
| --- | --- |
| `MetricsStoreTest` | 窗口计数与 P95、失败单独计数与错误率、路由按 P95 降序、样本超限后降级为近似 |
| `TraceTreeTest` | 父子还原与 self 归因、异常节点标记、折叠栈格式、单请求节点上限截断 |
| `TraceStoreTest` | 定长环形只保留最近 N 条、按 traceId 查回、关闭采样时不落盘 |
| `AsyncWorkServiceTest` | 提交/完成/拒绝计数、拒绝率、排队等待时长与 P95、池快照一致性 |
| `ThreadSamplerTest` | 能采到当前线程与状态分布、阻塞线程的栈顶停留 ≥ 500ms、忙碌线程排到榜前、视图条数受上限约束 |

## 目录

```
src/main/java/com/cjt/jvminsight/
  JvmInsightApplication.java      启动类（@EnableScheduling：采样与落盘和业务负载解耦）
  demo/DemoController.java        被测业务接口（编排：取载荷 → 主算 → 校验 → 等待）
  demo/AsyncController.java       投任务进有界池，满则 429 + Retry-After
  demo/WorkService.java           业务负载：真实 SHA-256 + 等待，方法带 @Trace
  demo/ChecksumService.java       二级校验（跨 Bean 才有嵌套节点）
  concurrency/AsyncWorkService.java   有界池 + 计数 + 排队等待环形缓冲
  concurrency/ThreadSampler.java      500ms 栈顶采样、停留计时、状态统计、热点排序
  concurrency/ConcurrencyStore.java   每秒落点 + 组装面板视图
  observe/ApiTimingAspect.java    耗时切面 + 调用树根节点 + X-Trace-Id
  observe/MetricsStore.java       秒级环形缓冲、分位、路由聚合
  observe/ObserveController.java  快照 / 调用树 / SSE / 状态
  observe/ConcurrencyController.java  /observe/concurrency（不污染接口统计）
  trace/Trace.java                @Trace 注解
  trace/TraceContext.java         单请求采集上下文（ThreadLocal）
  trace/TraceAspect.java          埋点切面
  trace/TraceTree.java            折叠成树 + 折叠栈
  trace/TraceStore.java           最近 N 条调用树
src/main/resources/static/
  dashboard.html                  单页看板（含调用树与并发面板）
  vendor/echarts.min.js           本地 ECharts 5.5.1
scripts/LoadGen.java              压测脚本（单文件源码）
docs/design.md                    设计与取舍
docs/l1-dashboard.png             L1 验收截图
docs/l2-dashboard.png             L1+L2 验收截图
docs/l3-dashboard.png             L1+L2+L3 验收截图
```

## 已知边界

- **同类内部调用不产生节点**：`this.xxx()` 不经过 Spring 代理，`@Trace` 静默失效。这是 L2 最容易踩的坑，所以编排放在 Controller、校验拆成独立 Bean。
- **trace 不跨线程**：`ThreadLocal` 只在请求线程里。`/api/async` 的任务线程看不到发起方的 traceId，L4 要显式传递上下文才能把异步段接进同一棵树。
- **线程采样靠 safepoint**：`getAllStackTraces()` 会让所有线程走一次 safepoint，所以间隔只能取 500ms 这一档；更细的采样得靠 JVMTI/JFR，那是 L4 的事。
- **栈顶停留是"同一帧连续出现"的时长**，不是"阻塞时长"：池线程连续跑短任务时它也会累加，看板上用状态列区分"执行中"和 `BLOCKED`。
- **单请求最多 512 个节点**：超出后只走业务不记账，响应里标 `truncated`。
- **路由维度是自进程启动累计**，只有窗口内的秒级时间轴才按 60 秒滚动；看板上已标注。
- **样本超上限后 P95 是采样估计**：每桶最多保留 2000 个原始耗时，页头会显示"样本超限，采样估计"。
- **数据在进程内存**，多实例各自为政。跨实例聚合要 collector，这也是 L4 Agent 化要面对的前提。

## 路线

| 级别 | 内容 | 状态 |
| --- | --- | --- |
| L1 | 接口耗时看板（AOP + 秒级环形缓冲 + SSE） | 已完成 |
| L2 | 单次请求调用树（traceId + 方法级埋点 → 树 + 折叠栈） | 已完成 |
| L3 | 线程与并发面板（有界池 + 排队时长 + 拒绝 + 栈顶停留 + 线程状态） | 已完成 |
| L4 | JVM 内部（Java Agent + 栈采样 + 火焰图 + GC/堆曲线） | 待做 |
