# 多 Agent 第二期：任务登记、后台执行、双向消息、Coordinator 模式

> 2026-12-01。状态：**阶段 1a、1b、1c 已实现**（见文末"10. 实现状态"和"11. 阶段 1c 实现状态"），阶段 2（Coordinator）已实现，见文末"12."。参考 `docs/cankao/Claude_Code_Multi_Agent_架构整理.md`（本地参考资料，未入库）（以下称"整理稿"）。写法按 `AGENTS.md`：以代码实际行为为准；"已核实"表示读过 Haocli 对应代码，"待核实"表示还没验证。整理稿里的 Claude Code 源码片段我没有对照过源码，只当作设计参考；整理稿自己也说明第 8 章是建议，不是已有能力。

## 1. 整理稿的架构 vs Haocli 现状

| 整理稿里的机制 | Haocli 现状（已核实） | 本期动作 |
|---|---|---|
| 工具隔离：通用黑名单、自定义 Agent 额外限制、后台用白名单 | 子 Agent 去掉 `agent`；explore 只读；自定义类型只收窄（上一期）。没有"询问用户"和"切换规划模式"这类工具，所以不需要对应黑名单。**没有后台 Agent，也就没有后台白名单** | 后台只开放只读类型（§3.2） |
| 上下文隔离按字段处理：克隆文件读取缓存、屏蔽全局写、保留任务通道、独立 ID + 深度 | 独立 `ConversationContext` 和 `TurnToolPolicy.fork()`；`subagent-N` 独立编号；预算挂父预算。**没有每 Agent 的文件读取缓存**（未发现对应结构），所以"克隆读取缓存"一项不适用；**没有 `parentId` 和深度字段**（递归被直接禁止，深度恒为 1） | 补 `parentId`、`depth`（§3.1） |
| 任务登记 `LocalAgentTaskState` | 子 Agent 只写会话记录，运行时没有登记表。另有 `DurableTaskManager`（SQLite，用于 CLI 级持久任务），状态为 enqueued/running/completed/failed/canceled | 新增内存登记表 `AgentRegistry`（§3.1），**不**复用 SQLite 那套 |
| 后台执行 + 完成通知（`task-notification`） | **没有**。`agent` 工具只能同步等结果 | §3.2、§3.3 |
| `SendMessage` + `pendingMessages`，在循环边界读取 | 没有子 Agent 的版本。已有用户到父 Agent 的"中途补充"：`TurnInputManager` + `ReActSteeringSafePoint`（STEER / ENQUEUE / INTERRUPT） | 子 Agent 侧新增同样的循环边界读取（§3.4） |
| 已停止 Agent 从 transcript 恢复 | 没有；子 Agent 一次性 | §3.5 |
| Coordinator 模式 | 没有。Haocli 的 **Team 模式是另一回事**：规划者 → 执行者池 → 检查者的固定流程，由 Java 编排，不是模型自己决定怎么派 | §4（新模式，Team 保留） |
| 独立验证 Worker | Team 里每步新建 Reviewer 实例，算有；模型驱动的流程里没有 | 写进 Coordinator 提示词（§4） |
| Fork + Prompt Cache | 没有 | **本期不做**，见 §5 |
| 并行 Worker | 上一期已做（只读） | 已完成 |

## 2. 取舍说明

- **登记表只放内存**：整理稿建议持久化。Haocli 的会话记录（`ConversationLedger`）已经持久化了子 Agent 的每条消息，审计够用；跨进程恢复子 Agent 的需求没有出现，先不引入 SQLite。登记表接口按"以后可以换持久实现"来写。
- **后台只开放只读类型**：后台 Agent 没人能回答审批。整理稿用"白名单默认不允许"解决，Haocli 里最稳的等价做法是后台只允许 `explore` 和只读自定义类型，写入型仍然必须前台串行。
- **不做"超过 2 分钟自动转后台"**：运行中的线程调用栈在父 Agent 的工具调用里，中途改成后台要拆开重接。第一版只支持显式 `background: true`。
- **后台子 Agent 不挂父预算**：父预算属于父 Agent 的一轮，后台子 Agent 可能跑得比这一轮还久。后台子 Agent 使用自己的轮数上限和一个单独的 Token 上限（`haocli.subagent.background.max.tokens`），用量写进完成通知。这是和前台子 Agent 的**刻意差异**，要在文档和 `/agents` 里写明。

## 3. 第一阶段设计：登记、后台、通知、消息、恢复

### 3.1 `AgentRegistry`（内存，一个会话一个）

记录（`record AgentTask`）：`id`（沿用 `subagent-N`，会话记录里的执行者名不变）、`parentId`（主 Agent 为 `main`）、`depth`、`type`、`label`、`prompt`、`status`（`PENDING / RUNNING / COMPLETED / FAILED / KILLED`）、`result`、`error`、`createdAt / startedAt / finishedAt`、`modelRequests`、`toolCalls`、`tokens`、`background`、`resumeCount`。

附带的可变部分：待处理消息队列（上限 20，满了拒收并告诉发送者）、该 Agent 的消息历史快照（供 §3.5 恢复，保留上限由 `haocli.subagent.transcript.max` 控制）、一个取消令牌。

- 深度：新增 `haocli.subagent.max.depth`，**默认 1**（行为不变：子 Agent 不能再派）。深度字段先用于审计和以后放开。
- 清理：会话结束丢弃；运行中的后台任务在会话关闭时收到取消。
- 线程安全：登记表所有读写在同一把锁里；状态迁移只允许 PENDING → RUNNING → 终态，非法迁移抛异常并有测试。

### 3.2 后台启动

`agent` 工具新增可选参数 `background`（布尔，默认 false）：

- 仅当 `type` 是只读类型（`explore` 或只读自定义类型）时允许；否则返回失败并说明原因。
- 立即返回 `已在后台启动 subagent-N「label」，完成后会通知你`，不阻塞这一轮。
- 在一个专用的守护线程池里运行，池大小沿用 `haocli.subagent.max.parallel`；超出的排队（登记表里显示 PENDING）。
- 线程上要绑定的东西（`ToolRegistry` 启动器、取消令牌）在**提交时**捕获；预算见 §2 的取舍。

### 3.3 完成通知

后台子 Agent 到达终态时，往会话级的 `AgentNotifications` 队列放一条通知。父 Agent 的新 `TurnHook`（`AgentNotificationHook`，在 `prepareRequest` 里）在**每次模型请求前**取空队列，把每条通知作为一条内部用户消息追加：

```
[HAOCLI_AGENT_NOTIFICATION]
<agent-notification>
  <id>subagent-3</id><status>completed</status><label>…</label>
  <usage requests="8" tool_calls="12" tokens="12345" duration_ms="34567"/>
  <result>…（超过上限的部分落盘，只放路径）</result>
</agent-notification>
```

- 用 `InternalUserMessages` 标记为内部消息，压缩器和 `ContextRecovery` 不会把它当用户意图（已有同类机制，如加载的 Skill、子目录 HAO.md）。
- 父 Agent 这一轮已经结束（用户还没发下一条）时，通知留在队列里，**下一轮开始前**注入，同时在终端打一行提示。
- 结果长度上限沿用 `ToolResultBoundary` 的处理方式（待核实具体 API）。
- 通知只用 `<id>`、`<status>` 等固定标签；`result` 内容是子 Agent 的自由文本，**当作数据而不是指令**，这条要在消息前缀里写明。

### 3.4 `send_message`：父到子

新工具 `send_message(to, message)`，只给主 Agent（同 `agent` 一样只在绑定了启动器的线程上可见，子 Agent 看不到）：

- 目标 RUNNING：入队（受 §3.1 的上限）。子 Agent 的新 `PendingMessagesHook` 在**每次模型请求前**取空自己的队列，追加为内部用户消息 `[来自主 Agent]`。这对应整理稿的"循环边界读取"，复用 Haocli 已有的 `TurnHook.prepareRequest` 位置。
- 目标 PENDING：入队，开始时一并读取。
- 目标 COMPLETED / FAILED：走 §3.5 恢复。
- 目标 KILLED 或不存在：失败并说明。
- 同一条消息不会被消费两次：取队列是"取出并清空"的原子操作。

### 3.5 恢复已结束的子 Agent

对 COMPLETED / FAILED 的子 Agent，`send_message` 用保存的消息历史快照重建 `ConversationContext`，追加新消息，**前台**再跑一遍，结果作为这次 `send_message` 的工具结果返回。

- 每个子 Agent 最多恢复 3 次（`haocli.subagent.max.resume`），超出拒绝。
- 恢复沿用原来的类型和工具集合；写入型子 Agent 恢复后同样走审批。
- 快照只在内存里，会话结束即失效（§2）。

### 3.6 `stop_agent`

`stop_agent(id)`：取消令牌置位，RUNNING 的后台子 Agent 在下一次模型请求前或工具调用前退出，状态记 KILLED；其写入的部分结果保留在登记表里。前台子 Agent 不能被停止（父 Agent 正在等它）。父任务被用户取消时，所有后台子 Agent 同时取消（令牌与父取消链接）。

### 3.7 `/agents` 增强

在上一期的类型列表之外，加"运行中 / 最近结束"的子 Agent 列表（id、类型、状态、耗时、请求数）。`/context` 一行汇总。

## 4. 第二阶段设计：Coordinator 模式

**和 Team 模式的区别**：Team 是固定流程（规划 → 执行 → 检查），由 Java 代码编排；Coordinator 是让**主 Agent 自己当协调者**，由模型决定派谁、派几个、什么时候验证。两者并存，名字不混用。

- 启用：`/mode coordinator`（或 `-Dhaocli.coordinator=on`），与 Team 模式互斥。
- 协调者的工具：`agent`（可 background）、`send_message`、`stop_agent`，加只读工具（用于不必派人的小问题）。**没有写文件、执行命令的工具**——整理稿强调协调者"自己不处理任务"，用工具集合硬限制，不只靠提示词。
- Worker：沿用现有类型。并行的只读 Worker 随便派；写入型 Worker 仍然一次只跑一个（没有 worktree 隔离，见 §6）。
- 协调者提示词要点（取自整理稿的流水线，写成约束）：先并行调研；**自己读懂结果、写出明确的实现规格再派实现 Worker，不要把调研结果原样转给下一个 Worker**；继续还是新建的判断（相关度高用 `send_message` 继续，走偏或需要独立验证就新建）；**验证必须派新的 Worker，不让实现者自己验证自己**；没有依赖才并行。
- 通知机制就是 §3.3，Coordinator 不需要另一套。

## 5. 不做的：Fork 与 Prompt Cache

整理稿自己也把 Fork 放在最后（8.6、8.7 的 P4），Haocli 这期同样不做，原因有两个，一个是工程上的，一个是验证上的：

1. **前缀一致性**：想命中缓存，子 Agent 的工具列表、系统提示词、消息前缀必须和父 Agent 一致。Haocli 现在子 Agent 的工具列表里**没有 `agent`**（`getToolDefinitions` 按线程绑定过滤），和父 Agent 不同，缓存前缀里工具在最前面，会整体失效。要做 Fork，子 Agent 必须保留同样的工具列表，调用 `agent` 时在运行期拒绝。这和上一期"子 Agent 看不到 `agent`"的约定冲突，需要单独设计。
2. **没法测**：是否真的省钱要看缓存命中数据，需要真实模型请求；`AGENTS.md` 目前暂停评测，没有明确同意不能调用真实模型。没有数据就不写代码。

Fork 留待评测恢复、有命中率数据之后再立项。

## 6. 仍不做

- 写入型子 Agent 并行（需要 git worktree 隔离）。
- 自动转后台（§2）。
- 子 Agent 换模型。
- 跨进程恢复子 Agent。

## 7. 测试计划

| 层 | 内容 |
|---|---|
| 单测 | 登记表状态迁移合法性与非法迁移；队列上限；并发入队/取空不丢不重；通知注入为内部消息且不进压缩摘要；`send_message` 对 RUNNING / PENDING / COMPLETED / KILLED / 不存在的分支；恢复次数上限；`stop_agent`；深度默认 1 |
| 集成（假模型） | 后台启动立即返回，父 Agent 继续；子 Agent 完成后通知在父 Agent 下一次请求前出现；子 Agent 在循环边界收到追加消息；用户取消父任务时后台子 Agent 全部停止；后台请求写入型类型被拒；Coordinator 的工具列表里没有写类工具 |
| 回归 | 上一期的并行与自定义类型测试保持通过 |

## 8. 落地顺序与验收

1. **阶段 1a**：`AgentRegistry`、深度字段、`/agents` 列表。验收：前台子 Agent 都能在登记表里看到完整生命周期，行为不变。
2. **阶段 1b**：后台启动 + 完成通知 + `stop_agent`。
3. **阶段 1c**：`send_message`（运行中）+ 恢复。
4. **阶段 2**：Coordinator 模式。
5. Fork 不排期（§5）。

每步带测试；真实模型评测不做。

## 9. 开放问题

- 结果过长时落盘的具体 API（沿用 `ToolResultBoundary` 还是 `ToolResultOffloader`），实现前读代码确认。
- 子 Agent 消息历史快照的内存上限怎么定，`ConversationContext` 是否已有取出消息列表的接口，待核实。
- 后台子 Agent 的 Token 上限默认值：没有数据，先取一个保守值，需要你定。

## 10. 实现状态（阶段 1a、1b）

2026-12-01 实现，默认开启（受 `HarnessFeatures` 的 `subagent` 开关控制，关掉时 `agent`、`stop_agent` 和通知钩子都不生效）。

| 部分 | 位置 | 与设计的差异 |
|---|---|---|
| 登记表 | `tool/AgentRegistry`：状态迁移、停止、通知队列、后台线程池；`ToolRegistry.agentRegistry()` 每个会话一个 | 与设计一致。保留最近 50 条，超出丢最老的已结束记录。**没有加 `haocli.subagent.max.depth`**：递归被直接禁止，深度恒为 1，加一个不起作用的属性没有意义，字段先用于审计 |
| 前台登记 | `SubAgentRunner.runForeground` 在登记表里走完 PENDING → RUNNING → 终态；达到上限前停止记为 COMPLETED 并在 `note` 里说明 | 设计表里没有 PARTIAL，这样映射 |
| 后台启动 | `agent` 工具新增 `background` 参数；`SubAgentRunner.launchBackground`；只允许 `explore` 和只读的自定义类型，可写类型直接拒绝 | 与设计一致 |
| 后台线程池 | 会话级守护线程池，大小取 `haocli.subagent.max.parallel`，队列 10，满了拒绝并把刚登记的记录置为 KILLED | 与设计一致 |
| 后台限制（保守值） | **200,000 Token、10 分钟、30 轮**；`haocli.subagent.background.max.tokens`、`haocli.subagent.background.timeout.minutes`、`haocli.subagent.max.turns` 可改 | 不挂父预算（见 §2）。Token 按每次请求的输入加输出累计，上下文越长消耗越快，所以 200,000 大约够十几轮中等上下文的请求 |
| 取消 | `LinkedCancellationToken`：既能被单独停止，又跟随启动它的那一轮的取消令牌；`CancellationContext.startIsolatedRun(token)` | 用户在**之后某一轮**按 Ctrl+C 不会取消更早启动的后台任务（那一轮的令牌不同），要用 `/agents stop` |
| 完成通知 | `AgentNotificationHook`（`beforeModelRequest`）+ `InternalUserMessages.AGENT_NOTIFICATION_MARKER`；只在绑定了启动器的主 Agent 循环里取队列，子 Agent 不取；结果转义并截断到 6000 字符 | 结果过长**直接截断**，不落盘（§9 的开放问题就此定为截断） |
| 终端提示 | 后台完成时，若父 Agent 这一轮还在跑，打一行提示；轮结束后撤掉出口 | 设计写的是"同时在终端打一行"，实现只在轮内打：轮外往输入提示符中间写字会弄乱界面。轮外完成的结果在下一轮第一次请求前注入 |
| `stop_agent` | 工具，和 `agent` 一样只在主 Agent 循环里可见；模型自己停的不再给它发通知 | 与设计一致 |
| `/agents` | 列出运行记录（id、状态、前台/后台、类型、请求数、耗时、标签）；`/agents stop <id|all>`，用户停的会给父 Agent 发一条通知 | 设计没写 `/agents stop`，补上：用户需要一个不经过模型的停止方式 |
| `/context` | 多一个"后台运行中 N 个" | 与设计一致 |

**测试**：`AgentRegistryTest`（11：合法与非法状态迁移、停止的每种状态、`stopAll`、通知只发一次且取出即清空、模型停与用户停的通知差异、结果转义与截断、4 个线程并发取通知不重不漏、淘汰、线程池拒绝、关联令牌）、`BackgroundSubAgentTest`（9：后台立即返回且通知在同一轮的下一次请求前出现、轮外完成的通知在下一轮第一次请求前注入、前台子 Agent 不取父 Agent 的通知、后台拒绝可写类型、`stop_agent` 停止并且不通知、`/agents stop` 停止并通知、前台也登记、保守默认值与可配置、自定义只读类型可后台而可写的不行）。

**未做**：无（阶段 2 见文末"12."）。（1c 见下一节。）

## 11. 阶段 1c 实现状态（`send_message` 与恢复）

| 部分 | 位置 | 与设计的差异 |
|---|---|---|
| 收件箱 | `AgentRegistry.sendMessage` / `Handle.drainMessages`：每个子 Agent 最多 20 条未读、每条最多 4000 字符；取出即清空 | 与设计一致 |
| 循环边界读取 | `PendingMessagesHook`（`beforeModelRequest`），由 `SubAgentRunner` 作为前置模块加进每个子 Agent 的循环；读到的内容作为一条用户消息 `[来自主 Agent 的补充指令]` 追加 | 不当内部消息处理，压缩时和任务说明一样保留 |
| `send_message` 工具 | `ToolRegistry`，只在主 Agent 循环里可见。运行中或排队的：入收件箱，立即返回；已结束的：恢复；前台运行中的、被停止的、不存在的：失败并说明 | 与设计一致 |
| 恢复 | `AgentRegistry.beginResume` + `SubAgentRunner.resume`：状态 COMPLETED / FAILED → RUNNING，恢复次数加一，用保存的对话重建 `ConversationContext`（复用 `restoreHistory`，不重复写会话记录），追加新指令后**在前台**重跑，结果作为 `send_message` 的工具结果返回 | `beginResume` 是**唯一**能离开终态的路径，有专门的测试 |
| 积压消息 | 子 Agent 结束时收件箱里还没读的消息不丢，恢复时和新指令一起交给它 | 设计的开放问题"停止时未消费的消息怎么处理"就此定为：保留到恢复 |
| 通知 | 同步恢复的结果已经作为工具结果交回，不再发通知（`quiet` 标记） | 与设计一致 |
| 对话快照 | 结束时保存，**最多保留最近 10 份**，超过 `haocli.subagent.transcript.max`（默认 300 条）的不保存 | 设计的开放问题"快照内存上限"：每份可能很大，所以用"最近 10 份 + 条数上限"双重限制，而不是只限条数 |
| 恢复次数 | 每个子 Agent 最多 3 次（`haocli.subagent.max.resume`） | 与设计一致 |
| `/agents` | 运行记录里多显示"恢复 N 次"和"未读消息 N 条" | 补充 |

**行为边界**：恢复用**当前**的工具策略和类型定义重建（类型已被删除或变成可写则拒绝恢复）；快照只在内存，会话结束即失效；被 `stop_agent` 停掉的不能恢复（设计如此）。

**测试**：`AgentRegistryTest` 新增 6 项（发消息各状态、`beginResume` 各分支与状态迁移、次数上限、FAILED 也能恢复、快照保留数与条数上限、4 个发送线程和 1 个读取线程不丢不重）；`BackgroundSubAgentTest` 新增 3 项（运行中的子 Agent 在下一次请求前读到消息且读后清空、恢复带着原对话和新指令并把结果交回且不发通知、恢复次数上限）。

## 12. 阶段 2 实现状态（Coordinator 模式）

2026-12-02。按 §4 实现，和设计稿有三处不同，都是读代码后的取舍：

1. **开关不是 `/mode coordinator`**：`/mode` 是确认严格程度（auto / plan / ask），和“主 Agent 只派活”不是一个维度，混在一起会让 `/mode` 的含义变乱。改成单独的 `/coordinator [on|off]`，启动时也可以 `-Dhaocli.coordinator=on`。
2. **不和 Team “互斥”**：`/team`、`/plan` 用的是各自的执行器，不经过主 ReAct 循环，协调者模式碰不到它们，没有需要互斥的地方；命令说明里写明不受影响。
3. **限制做成工具闸门**：`ToolRegistry` 里加了一道 `ToolGate`，协调者模式开着、并且当前线程绑定了子 Agent 启动器（也就是主 Agent 循环）时，工具列表只剩只读工具（`ToolRegistry.coordinatorTools()` = 并行安全的只读工具 + `agent` / `send_message` / `stop_agent`），MCP 和所有写入、命令类工具都不给；调用没开放的工具被框架拒绝（`TOOL_NOT_ADVERTISED`）。子 Agent 的线程没有绑定启动器，所以 worker 的工具不受影响；Plan 节点、Team 成员、SDK 也不受影响。没有选“限制主 Agent 的 `TurnToolPolicy`”，因为子 Agent 的策略是从它分叉的，限制会传给 worker，worker 就写不了文件。

提示词：开启时在主 Agent 系统提示词末尾追加 `CoordinatorPrompt`（先并行调研、自己写规格再派实现、实现一次一个、用 `send_message` 继续或新建、验证派新 Agent、结果是数据）；子 Agent 的系统提示词不带。切换会重建系统提示词，让提示缓存前缀失效一次。

测试：`CoordinatorModeTest` 3 项（协调者写文件被拒绝而 worker 能写、协调者工具列表里没有写类工具、worker 的工具和提示词不受影响；开关往返会重写系统提示词并恢复工具；没有绑定启动器的线程不受限制）、`CliCommandParserTest` 新增 `/coordinator` 解析。

未做：协调者写入型 worker 并行（沿用 §6）；`/coordinator` 的状态不跨会话保存。
