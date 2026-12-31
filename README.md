# JVM Insight

Java 运行时观测台。分四级往上长：L1 接口耗时 → L2 单次请求调用树 → L3 线程与并发 → L4 JVM 内部。
**四级已全部完成**：应用把每个接口的真实耗时按秒聚合成时间轴，把最近若干次请求展开成方法级调用树，
持续采样线程池与线程栈顶，再挂一个 Java Agent 做字节码埋点与栈采样，最后把采样折成火焰图、配上堆与 GC 曲线。

![看板：60 秒窗口 33916 请求 / 吞吐 565 req/s / P95 125ms；中层为调用树（含 Agent 补上的同类调用节点），底部为线程并发与 JVM 内部（火焰图 + 堆 / GC）](docs/l4-dashboard.png)

不是"接一个 Actuator 就完事"：

- 分位数用桶内原始样本排序求得，不是估个均值；
- 失败请求单独计数，5xx 也算失败；
- 秒级窗口用定长环形缓冲原地复用，不需要清理任务；
- 调用树由自研 traceId + 埋点折叠而来，同一份数据再压平成"折叠栈"——L4 的火焰图直接吃这一份；
- 线程池是**有界**的（8 线程 + 32 队列），拒绝是显式信号（429 + `Retry-After`），不是等内存涨到 OOM；
- 埋点分两条路：**默认走 AOP**，挂上 Agent 后改由**字节码**埋点接管，同类内部调用也能成节点；
- 火焰图不是画着好看：它是 20ms 一次的全进程栈采样，聚合窗口 30 秒，宽度就是样本占比。

## 能力一览

| 能力 | 实现位置 | 说明 |
| --- | --- | --- |
| 接口耗时采集 | `observe/ApiTimingAspect` | AOP 拦截 `demo` 包下的 REST 方法；抛异常与返回 5xx 都记失败，业务响应不被改写 |
| 秒级窗口 | `observe/MetricsStore` | 60 个桶按 `秒 % 60` 落位，写入时发现桶属于别的秒就地清零复用 |
| 分位数 | `observe/MetricsStore` | 每桶保留原始耗时（默认上限 2000/秒），排序取 P95；超限后标记 `p95Exact=false` |
| 路由维度 | `observe/MetricsStore` | 按 `方法 + 路径模板` 聚合，取 `HandlerMapping.BEST_MATCHING_PATTERN` 避免路径参数炸开基数 |
| traceId | `trace/TraceContext` | 每个请求一个 ID，写进响应头 `X-Trace-Id`，可凭它回查调用树 |
| 方法级埋点（AOP） | `trace/TraceAspect` + `@Trace` | 进入记 (名字, 深度, 时间)，退出补时长；Agent 在场时自动让位，避免重复记 |
| 方法级埋点（字节码） | `agent/TraceTransformer` | ASM 改写 `demo` 包中带 `@Trace` 的方法，入口插 `enter`、每个出口（含 ATHROW）插 `exit` |
| 调用树折叠 | `trace/TraceTree` | 靠深度单调性一次线性扫描还原父子，`self = total - 子节点之和` |
| 折叠栈 | `trace/TraceTree#foldedStacks` | root-to-leaf 拼成 `a;b;c 毫秒`，与 Agent 的采样折叠栈同一格式 |
| 有界业务线程池 | `concurrency/AsyncWorkService` | `core=max=8`、`ArrayBlockingQueue(32)`、满了计数并抛 `RejectedExecutionException`；`/api/async` 转成 429 |
| 排队等待时长 | `concurrency/AsyncWorkService` | 提交与开跑各记一次时间，4096 长环形存等待时长，求平均与 P95 |
| 线程栈顶采样 | `concurrency/ThreadSampler` | 每 500ms 一次 `Thread.getAllStackTraces()`，按线程记住"栈顶 + 起始时间"算停留 |
| 并发时序 | `concurrency/ConcurrencyStore` | 每秒落一个 (活跃, 积压, 完成增量, 拒绝增量) 到 60 格环 |
| 栈采样（Agent） | `agent/StackSampler` | 每 20ms 抓全进程栈，剥掉框架帧后按"折叠栈"聚合，30 秒滚动窗口，结果走 JMX 暴露 |
| 堆与 GC | `jvm/JvmProbeStore` | 每秒采 `MemoryMXBean` 堆占用与 `GarbageCollectorMXBean` 累计暂停，算每秒增量 |
| 实时推送 | `observe/ObserveController` | `/observe/stream` 以 SSE 每 1 秒推一整帧快照，前端不轮询 |
| 看板 | `static/dashboard.html` | KPI、每秒请求数、耗时分布、慢接口 Top、路由明细、调用树、线程并发、火焰图 + 堆/GC |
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

## Agent：为什么非要改字节码

同一份请求，挂 Agent 前后节点数不一样，这是最直接的证据：

| | 节点数 | 树上有什么 |
| --- | --- | --- |
| 只有 AOP（不挂 Agent） | 6 | `payload`、`digest`、`verify → ChecksumService.sum`、`settle` |
| 挂上 Agent | **7** | 上面这些 + **`WorkService.hash`** |

差的那一个就是 `digest` 里 `this.hash(...)` 的同类内部调用。Spring AOP 靠代理，代理只能拦住"从外面调进来"，`this` 调用不经过代理，节点就没了。Agent 改的是类文件本身，谁调都一样：

```
GET /api/normal                     34.58 ms   self 0.66   100%
├─ WorkService.payload              0.008 ms
├─ WorkService.digest               0.276 ms   self 0.003
│   └─ WorkService.hash             0.274 ms   self 0.274   ← AOP 记不到，字节码记得到
├─ WorkService.verify               0.323 ms
│   └─ ChecksumService.sum          0.306 ms
└─ WorkService.settle              33.309 ms   ★ 热点：等外部延迟
```

几条硬约束：

- **只改 `demo` 包**。观测工具不该无差别改写全世界的字节码，改写面越大加载期风险越大；
- **改写失败必须回退原始字节**。观测工具把业务类改坏是最不可接受的故障，所以 `transform` 里任何异常都 `return null`；
- **两遍扫描**。ASM 的注解在 `visitMethod` 返回之后才被访问，想"看到注解再决定插不插指令"，一遍做不到；
- **配对不靠假设**。异常从方法里抛穿时，内层的 `exit` 根本不会执行，所以退出时按方法名从栈顶往下找同名帧，中途跳过的帧按"异常中断"关闭并标失败（`AgentHooksPairingTest` 覆盖了这条）；
- **Agent 在场要能被应用感知**。`premain` 写系统属性，应用读属性决定 AOP 让位——两边不共享类（Agent 在系统类加载器，业务在 Spring Boot 自己的加载器里）。

## 火焰图在量什么

Agent 每 20ms 抓一次全进程线程栈，只保留"从我们的代码进来到栈顶"那一段，并且**丢掉中间的框架帧**：

```
采到的原始栈：DemoController.slow → CglibAopProxy.intercept → ReflectiveMethodInvocation.proceed
              → ApiTimingAspect.time → …（十几层）… → WorkService.settle → Thread.sleep0
折叠成：      demo.DemoController.slow;demo.DemoController.run;demo.WorkService.settle
```

丢掉的是"谁调用的"，保留的是"卡在什么上"。全画出来就是一张框架目录，看不出业务卡在哪；这一点在面板和这里都写明，免得被当成"采样丢了帧"。

堆与 GC 是另一条线：每秒读 `MemoryMXBean` 的堆占用、`GarbageCollectorMXBean` 的累计暂停次数与毫秒，差分成"每秒几次、暂停占比多少"。KPI 用窗口合计而不是"最近一秒"——一秒里没发生 GC 不代表没 GC，单秒口径会一直闪 0。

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
# 1. 先打 Agent（独立小工程，ASM 已打进 jar，不需要应用提供依赖）
cd agent
mvn -s ..\.tools\settings.xml package      # 产出 agent\target\jvm-insight-agent.jar
cd ..

# 2. 再打应用
mvn -s .tools\settings.xml package

# 3a. 不带 Agent（L1~L3 的行为，埋点走 AOP）
java -jar target\jvm-insight-0.1.0.jar

# 3b. 带 Agent（多出字节码埋点 + 火焰图；interval 是采样间隔，默认 20ms）
java -javaagent:agent\target\jvm-insight-agent.jar=interval=20 -jar target\jvm-insight-0.1.0.jar
```

Agent 是**启动期挂载**，不支持运行时 attach 自己（JDK 9 之后自 attach 默认被禁止）。判活看两个地方：
启动日志里的 `[jvm-insight-agent] v0.1.0 premain: ...`，以及 `curl http://127.0.0.1:9600/observe/jvm/diag`。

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
curl.exe http://127.0.0.1:9600/observe/jvm                      # 堆 / GC / Agent 采样折叠栈
curl.exe http://127.0.0.1:9600/observe/jvm/diag                 # Agent 判活（属性、MBean、注入计数）
curl.exe -D - http://127.0.0.1:9600/api/slow                    # 响应头里带 X-Trace-Id
```

被测接口：`/api/fast`（约 2ms）、`/api/normal`（约 25ms）、`/api/slow`（约 130ms）、
`/api/flaky`（30% 返回 503）、`/api/work?ms=300`（指定耗时）、`/api/async?tasks=&ms=`（投进有界池，满则 429）。
耗时来自真实的 SHA-256 计算 + 等待，不是纯 sleep。

## 实测

12 线程、70 秒混合压测，**带 Agent**（`LoadGen` 权重：fast 37%、normal 30%、slow 15%、flaky 10%、async 8%）：

| 指标 | 实测值 | 说明 |
| --- | --- | --- |
| 客户端请求 | 29799（成功 28895 / 失败 904） | 吞吐 425.7 req/s，与不挂 Agent 的 425.1 req/s 基本同量级 |
| 失败率 | 3.03% | flaky 权重 10% × 失败概率 30% = 期望 3%；async 的 429 记成功（背压不是故障） |
| 看板窗口 | 33916 请求 / 吞吐 565 req/s / P95 125ms / 错误率 3.05% | 见截图（窗口里叠加了一轮额外的 async 加压，故吞吐高于客户端口径） |
| 调用树 | 每次请求 **7** 个节点 | 比不带 Agent 多一个 `WorkService.hash`（同类内部调用）；`sum(self)` 与根节点总时长差 0.05ms 以内 |
| Agent 注入 | 2 个类 / 6 个方法 | 只改 `demo` 包，改写失败一律回退原始字节 |
| 栈采样 | 20ms 一次、30 秒滚动窗口 | 压测中累计 99536 个栈样本、28 条不同折叠栈、0 丢弃 |
| 线程池 | 活跃 8/8、队列 28/32、拒绝 843、排队 P95 355ms | 池满时 `/api/async` 返回 429，压力退去后回到空闲 |
| 堆 / GC | 57 / 7996 MB，60 秒 26 次 GC，暂停占比 0.06% | 每秒采一次，KPI 用窗口合计而不是"最近一秒" |
| 单元测试 | 17 个用例 | 上表之外再加 3 个：字节码埋点的正常配对、异常跳层、跨请求残留 |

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
| `AsyncWorkServiceTest` | 提交/完成/拒绝计数、拒绝率、排队等待时长与 P95、池快照一致性 |
| `ThreadSamplerTest` | 能采到当前线程与状态分布、阻塞线程的栈顶停留 ≥ 500ms、忙碌线程排到榜前、视图条数受上限约束 |
| `AgentHooksPairingTest` | 正常嵌套 LIFO 关闭、异常跳层把内层标失败而不是泄漏、跨请求残留帧不误关下一个请求 |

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
  observe/JvmController.java      /observe/jvm + /observe/jvm/diag
  jvm/JvmProbeStore.java          堆 / GC 每秒采样 + 经 JMX 读 Agent 采样
  agent/AgentHooks.java           字节码注入的落点：按方法名配对、跨请求不误关
  trace/Trace.java                @Trace 注解
  trace/TraceContext.java         单请求采集上下文（ThreadLocal）
  trace/TraceAspect.java          埋点切面（Agent 在场时让位）
  trace/TraceTree.java            折叠成树 + 折叠栈
  trace/TraceStore.java           最近 N 条调用树
agent/                            Java Agent 独立工程（自带 ASM，打成自包含 jar）
  src/main/java/com/cjt/jvminsight/agent/
    InsightAgent.java             premain：挂 transformer、起采样、注册 MBean
    TraceTransformer.java         ASM：两遍扫描 + 注释@Trace 的方法插 enter/exit
    StackSampler.java             20ms 全进程栈采样 → 折叠栈（30 秒滚动窗口）
    StackSamplerMBean.java        与应用之间唯一的通道（JMX）
  pom.xml                         shade 打包，Manifest 写 Premain-Class
src/main/resources/static/
  dashboard.html                  单页看板（调用树 + 并发面板 + 火焰图 + 堆/GC）
  vendor/echarts.min.js           本地 ECharts 5.5.1
scripts/LoadGen.java              压测脚本（单文件源码）
docs/design.md                    设计与取舍
docs/l1-dashboard.png             L1 验收截图
docs/l2-dashboard.png             L1+L2 验收截图
docs/l3-dashboard.png             L1+L2+L3 验收截图
docs/l4-dashboard.png             L1+L2+L3+L4 验收截图
```

## 已知边界

- **同类内部调用**：只有挂 Agent 时才有节点。不挂 Agent 时 `this.xxx()` 不经过 Spring 代理，`@Trace` 静默失效——所以编排放在 Controller、校验拆成独立 Bean，这是 AOP 时代的写法；Agent 时代则靠字节码覆盖。
- **trace 不跨线程**：`ThreadLocal` 只在请求线程里，`/api/async` 的任务线程看不到发起方的 traceId。把异步段接进同一棵树需要显式传递上下文，本版没做。
- **线程采样靠 safepoint**：`getAllStackTraces()` 会让所有线程走一次 safepoint，所以线程榜取 500ms 一档、火焰图取 20ms 一档；再细就得 JVMTI/JFR。采样本身有偏置（偏向 safepoint 时刻的栈），这点任何采样型 profiler 都一样。
- **火焰图丢框架帧**：只保留"我们的帧 + 栈顶那一帧"，Spring 代理与反射帧被折叠掉，所以它回答"卡在哪"而不是"谁调用的"。要看完整调用链用 L2 的调用树。
- **火焰图是 30 秒滚动窗口**：翻旧账不是它的职责，否则启动期的一次性栈会永久占屏。
- **Agent 只支持启动期挂载**：JDK 9 之后不允许自 attach，运行中加不上。
- **栈顶停留是"同一帧连续出现"的时长**，不是"阻塞时长"：池线程连续跑短任务时它也会累加，看板上用状态列区分"执行中"和 `BLOCKED`。
- **单请求最多 512 个节点**：超出后只走业务不记账，响应里标 `truncated`。
- **路由维度是自进程启动累计**，只有窗口内的秒级时间轴才按 60 秒滚动；看板上已标注。
- **样本超上限后 P95 是采样估计**：每桶最多保留 2000 个原始耗时，页头会显示"样本超限，采样估计"。
- **数据在进程内存**，多实例各自为政。跨实例聚合要 collector——Agent 那层已经有 MBean 通道，接 collector 是下一步。

## 路线

| 级别 | 内容 | 状态 |
| --- | --- | --- |
| L1 | 接口耗时看板（AOP + 秒级环形缓冲 + SSE） | 已完成 |
| L2 | 单次请求调用树（traceId + 方法级埋点 → 树 + 折叠栈） | 已完成 |
| L3 | 线程与并发面板（有界池 + 排队时长 + 拒绝 + 栈顶停留 + 线程状态） | 已完成 |
| L4 | JVM 内部（Java Agent 字节码埋点 + 20ms 栈采样 + 火焰图 + GC/堆曲线） | 已完成 |
