# HaoCli 运行时架构

> 2026-11-28 架构收敛后的现状。以代码为准；进度和下一步见 [HAO-ARCHITECTURE-ROADMAP](../plans/active/HAO-ARCHITECTURE-ROADMAP.md)。

## 1. 一句话

所有执行方式（ReAct、Plan 任务节点、Team 子 Agent、进程内 SDK）都跑在同一个最小内核 `AgentLoop` 上；上下文压缩、诊断注入、Skill 注入、提醒等能力以 `TurnHook` 模块挂上去，由组装方决定挂哪些；规划、DAG 调度、团队协作这些策略留在内核之外。

```mermaid
flowchart TB
  subgraph Entry[入口]
    CLI[交互 CLI / TUI]
    HL["-p 无界面"]
    API[Runtime API]
    SDK[HaoRuntime SDK]
  end
  subgraph Strategy[策略层（内核之外）]
    PE[PlanExecuteAgent<br/>规划 · DAG · 重规划 · 汇总]
    TO[AgentOrchestrator<br/>Team 编排 · 审查 · 重试]
  end
  CLI --> AG[Agent ReAct]
  HL --> AG
  API --> AG
  CLI --> PE
  CLI --> TO
  PE -->|每个任务节点| LOOP
  TO -->|planner / worker / reviewer| SUB[SubAgent] --> LOOP
  AG --> LOOP
  SDK --> LOOP
  LOOP[AgentLoop 内核] --> HOOKS[TurnHook 列表<br/>DefaultTurnHooks 组装]
  LOOP --> POLICY[TurnToolPolicy → ToolRegistry<br/>校验 · 策略 · 审计 · 落盘]
  LOOP --> EV[AgentEvent 事件流]
  LOOP --> LLM[LlmClient]
```

## 2. 模块职责边界

| 模块 | 负责 | 不负责 |
|---|---|---|
| `AgentLoop` | 一轮“调模型 → 执行工具 → 写回对话”，处理取消、Steering 安全点、预算、截断、上下文重试与事件。模型请求计数和持久化回调只属于当前轮次 | 压缩算法、Skill 加载、记忆、LSP、规划、团队管理、可选模块与持久化的组装 |
| `TurnHook` | 四个挂点：请求前、工具结果追加前（可改写，不能改条数和顺序）、追加后、上下文超长 | 跳过内核的取消、预算、策略检查 |
| `DefaultTurnHooks` | 组装点：按 `HarnessFeatures` 生成默认模块列表（LSP 诊断 → 五层压缩 → 资源失败观察 → Skill 注入 → 重复调用提醒），可在前面加调用方自己的模块；每次运行新建实例 | 运行逻辑 |
| `ConversationContext` | 管理一个 Agent 发给模型的消息，并向读取方提供只读视图。压缩、恢复和移除历史图片时追加视图检查点，清空时追加事件，会话记录继续保留 | 跨 Agent 共享 |
| `PlanExecuteAgent` | 规划、计划审阅、DAG 依赖和并行批次、失败重规划、结果汇总；每个任务节点建独立对话交给内核 | 模型—工具循环（已删除） |
| `AgentOrchestrator` / `SubAgent` | Team 的规划、分派、审查和重试；每个子 Agent 一份独立对话，经内核执行，planner / reviewer 的轮次不带工具 | 模型—工具循环（已删除） |
| `HaoRuntime` | 进程内入口：显式注册模型、工具、上下文、权限、上限、事件；每次 `run` 是独立任务；`cancel()` | CLI、TUI、MCP、会话恢复 |
| `TurnToolPolicy` / `ToolRegistry` | 本轮工具策略、参数校验、PathGuard / CommandGuard、HITL / 白名单、审计、大结果落盘、并行只读调度 | 判断任务是否结束 |

## 3. Pi 最小内核思想的吸收情况

| 思想 | 现状 | 证据 |
|---|---|---|
| 内核只做循环协议 | 已做到：内核里没有压缩、Skill、记忆、LSP 的实现 | `AgentLoop.createHooks()` 只调用注入的 `Supplier<List<TurnHook>>` |
| 扩展通过组合接入 | 已做到：`DefaultTurnHooks` 组装，调用方可在前面加模块（Plan / Team 用它挂评测观察模块） | `DefaultTurnHooks.withLeading` |
| 扩展失败不拖垮内核 | 已做到：模块抛错只记日志跳过；改写工具结果时改了条数或顺序会被丢弃，配对不破坏 | `UnifiedKernelTest.injectedHooksRunInOrderAndAFailingOrMisbehavingHookCannotBreakPairing` |
| 所有执行方式一个循环 | 已做到：ReAct、Plan 任务节点、Team 子 Agent、SDK 都用 `AgentLoop`；Plan 和 SubAgent 的私有循环删除（SubAgent 823 → 718 行，PlanExecuteAgent 1416 → 1281 行） | `dc73943` |
| 扩展机制对外开放 | 已做到（SDK 范围）：嵌入方用公开的 `HaoRuntime.Hook`（请求前 / 工具结果后，只读对话视图、追加备注、发提示），内部适配成 `TurnHook`；内部的 `TurnHook` 本身不公开 | `HaoRuntimeExampleTest.embedderHooksSeeToolResultsAddNotesAndCannotBreakTheRun` |
| 依赖方向有测试守着 | 已做到：内核不准依赖界面、入口、MCP、评测和具体可选能力；SDK 不准依赖 CLI / TUI / MCP / 评测；产品代码不准依赖评测包 | `ArchitectureBoundaryTest` |

后台任务在当前轮次注入必须成功的检查点回调。检查点写入失败会中止执行，避免工具先执行、进度后丢失。可选的 `TurnHook` 和显示事件仍沿用各自的容错行为。

交互式 Plan 和 Team 在调度层用 `GraphRunStore` 保存依赖关系、节点状态和结果，并通过 `/resume graph` 恢复。已完成的节点结果用于原有的依赖输入，未确认结果的节点暂停供人工核实。有安全依赖的待执行节点继续交给各自的调度器。

统一后 Plan 和 Team 新得到的保护：截断的工具调用不执行、上下文超长紧急压缩、取消检查、五层压缩全部生效并服从消融开关（以前只有清理 + 摘要两层，消融开关对它们无效）。

## 4. 进程内 SDK（HaoRuntime）

```java
HaoRuntime runtime = HaoRuntime.builder()
        .model(llmClient)                       // 任意 LlmClient
        .projectRoot(workspace)                 // 文件工具只能访问这里
        .tool(new OrderStatusTool())            // com.haocli.tool.Tool
        .context(task -> "订单号都是数字")        // 可信的嵌入方上下文
        .permissions(UnattendedPermissions.READ_ONLY)   // 默认只读
        .limits(new RunLimits(50, 2_000_000, Duration.ofMinutes(30)))
        .onEvent(event -> log(event))
        .build();
HaoRuntime.RunResult r = runtime.run("查一下订单 42");   // status / answer / reason / requests / tokens / ms
```

- 权限复用无人值守白名单（和 `-p`、Runtime API 同一套）：只读工具始终可用；写文件和有副作用的自定义工具只在 `edit` 下可用；命令要逐条列出；不支持 `sandbox`
- 验收示例 `src/test/java/com/haocli/sdk/example/HaoRuntimeExampleTest.java`：放在内核包之外，只用公开 API，假模型完成两步工具调用、上下文进系统提示词、事件和结构化结果、只读拒绝写文件、取消
- 自定义模块：`.hook(HaoRuntime.Hook)`，在内置模块之后按注册顺序调用，出错只记日志
- 还没有：多轮会话、流式回调之外的异步 API、独立 Maven 模块

## 5. 评测观察（审计）怎么保持不变

Plan 和 Team 的评测审计依赖执行过程中的观察事件。迁移到内核后：
- Plan：排在最前面的观察模块在 Skill 注入改写**之前**发 `ToolBatchReturned`，拿到的是原始工具结果；模型调用失败时重新抛出原始异常（`AgentLoop.Result.failure`），重规划和审计记录的异常类名不变
- Team：观察模块在压缩之前发 `CompactionScopeUnsupported`，摘要压缩事件、工具批次、预算收尾的迭代号和以前一致
- 证据：`PlanExecutionObservationTest`、`TeamExecutionObservationTest` 全过；`-Pbenchmark` 失败名单和 `38bdb3b` 逐条一致

## 6. 已知的有意行为变化

- Team 子 Agent 现在也做第 2 层历史裁剪，只保留最近 1 条带图片的消息（以前保留全部）
- 子 Agent 被取消时返回错误消息（以前没有取消检查，会继续跑）

## 7. 工具安全执行管道（2026-11-28）

所有入口（ReAct、Plan 任务节点、Team 子 Agent、SDK、`-p` / Runtime API / 后台任务）最终都调 `ToolRegistry` 的两个公开入口之一，而两个入口都只走一条管道，顺序固定在 `ToolRegistry.executeThroughPipeline`：

```mermaid
flowchart TB
  CALL[模型的工具调用] --> TP[TurnToolPolicy 本轮工具策略<br/>只执行本轮允许的工具 · 网址来源 · 浏览器租约<br/>拒绝：DENY_TURN_POLICY]
  TP --> GATE[ToolGate 检查链（非交互）<br/>无人值守白名单 等<br/>拒绝：DENY_UNATTENDED …，统一审计一次]
  GATE --> APPROVAL[ApprovalStage 审批阶段（只在交互入口装配）<br/>参数预检 → MCP 信任/配置变化使会话授权失效 → 权限规则 DENY/ASK/ALLOW<br/>→ 命令里有陌生网址就弹框 → auto 审查 / 人工确认<br/>结果：执行 · DENY_PERMISSION / DENY_AUTO_REVIEW / DENY_HUMAN · SKIPPED]
  APPROVAL -->|批准：带 MCP 注册快照执行| DISPATCH[调度层（不可绕过）<br/>参数校验 → 浏览器检查 → 启动闸门<br/>→ PathGuard / CommandGuard / 资源上限 / 沙箱<br/>拒绝：DENY_PATH / DENY_COMMAND / DENY_LIMIT / DENY_POLICY]
  DISPATCH --> EXEC[登记有副作用的操作 · 执行 · 报告状态]
  EXEC --> WRAP[审计 · 大结果落盘 · 不可信包装 · 调用和结果配对]
```

- **ALLOW / DENY / REQUIRE_APPROVAL**：检查链只有放行和拒绝；“需要审批”在审批阶段内解决（弹确认框或 auto 审查），结果是执行、拒绝（`DENY_HUMAN` / `DENY_AUTO_REVIEW` / `DENY_PERMISSION`）或跳过（`SKIPPED`），不会被当成普通拒绝。无人值守入口没有审批阶段，需要审批的工具由白名单直接拒绝（ADR-0003：无人值守永不升级）
- **命令里的陌生网址**（2026-12-22）：`TurnToolPolicy` 认出来以后不自己拍板，看这个入口谁能点头（`ToolRegistry.unknownUrlApprover()`）。交互入口交给审批阶段弹框，逐次确认；无人值守入口由启动时逐字列出的命令或容器模式决定；没有说明的入口直接拒绝
- **审批后硬检查照样生效**：人批准了也越不过 PathGuard（`ToolPipelineTest.approvalNeverOverridesTheHardGuards`）
- **防止“批准”和“执行”之间换工具**：HITL 批准后用 `doExecuteMcpToolBound(…, 审批时的注册快照, …)` 执行；MCP 配置、信任或运行状态变化时拒绝并清掉会话授权（`HitlPermissionRuleIntegrationTest` 的 5 个 MCP 用例）
- **审计**：检查链拒绝由 `ToolRegistry` 统一记一次；审批阶段的决定由 HITL 记（带审批人：policy / user / auto）；执行和调度层拒绝由调度层记
- **不可绕过**：以前 `ToolRegistry.executeTool(String)` 直接调 `doExecuteTool`，会跳过检查链，已修；`ArchitectureBoundaryTest` 禁止产品代码重写公开执行入口（评测包的 `BenchmarkToolRegistry` 单独列出）
- 有副作用的操作在调用实现前由 `ToolEffectGuard` 登记。命令启动后超时或取消、MCP 结果丢失以及运行进程退出时保留记录。相同项目中重提同一工具和参数会被跳过，正在执行的记录有文件锁保护。完成后的明确结果允许用户再次提交。读写权限、命令沙箱、文件范围和 MCP 绑定检查继续随每次派发执行。

修改前：

```mermaid
flowchart TB
  CALL2[工具调用] --> TP2[TurnToolPolicy]
  TP2 --> SUB{哪个子类？}
  SUB -->|HitlToolRegistry 重写 executeToolOutput| H[权限规则 / HITL / auto 审查]
  SUB -->|HeadlessToolRegistry 重写 executeToolOutput| U[无界面白名单]
  SUB -->|ToolRegistry.executeTool String| D2[直接 doExecuteTool<br/>（跳过上面所有检查）]
  H --> D[调度层]
  U --> D
```

还没做：交互模式默认 `auto` 沙箱（ADR-0003，涉及交互和默认权限，需要先和用户确认）；`BenchmarkToolRegistry` 的工具裁剪仍以普通失败返回（评测审计依赖，不改）。

## 8. 主 Agent 派子 Agent（`agent` 工具，2026-11-29）

此前多 Agent 只有用户手动进入的 `/plan` 和 `/team`，主 Agent 不能自己决定把一项任务交出去。现在主 Agent（交互 ReAct 和 `-p`）多了一个 `agent` 工具：

| 参数 | 含义 |
|---|---|
| `description` | 3 到 10 个字的简述，显示给用户 |
| `prompt` | 交给子 Agent 的完整任务说明（子 Agent 看不到主对话） |
| `type` | `explore`（默认，只读：搜索、读文件、查资料）或 `general`（和主 Agent 一样的工具） |

| 设计点 | 做法 | 代码 |
|---|---|---|
| 同一个内核 | 子 Agent 跑 `AgentLoop` 和默认模块；工具调用走同一个 `ToolRegistry` 安全管道，交互模式下修改仍要人工确认 | `SubAgentRunner` |
| 上下文隔离 | 全新 `ConversationContext`：系统提示词（同样的项目规则和 Skill 索引，加子 Agent 说明）+ 任务说明；只有结论作为工具结果回到主对话 | `SubAgentRunner.launch` |
| 权限只收不放 | 工具策略从主 Agent 这一轮分叉（网址来源等限制继承）；`explore` 再限定为只读工具，硬调写工具得到 `deny_turn_policy` | `TurnToolPolicy.forkRestrictedTo` |
| 不能嵌套 | 工具只在绑定了执行者的线程上出现；子 Agent 运行期间解除绑定，Plan 节点、Team 成员、SDK 也看不到它 | `ToolRegistry.bindSubAgentLauncher` |
| 预算共用 | 子 Agent 在同一线程上运行，`AgentBudget` 自动挂到外层预算：请求次数、Token、时间都计入主 Agent 的上限；单个子 Agent 另有 30 次请求上限（`-Dhaocli.subagent.max.turns`） | `AgentBudget.attachParent`、`AgentLoop.run` |
| 可审计 | 子 Agent 的消息写进同一份会话记录，执行者名字是 `subagent-N`；`agent` 调用本身照常审计 | `ConversationContext.attachLedger` |
| 显示 | 主 Agent 的事件流里只出现开始、每个工具调用摘要、结束三类提示；子 Agent 的用量不重复计入事件统计 | `SubAgentRunner.Progress` |
| 开关 | `--harness-disable subagent` | `HarnessFeatures` |

和 Claude Code 的对照：相当于它的子 Agent（全新上下文、做完交回结论），没有 fork（继承父上下文）和 Agent Teams（队友间双向消息）。父子通信仍是单向的：派发一次，结束时回传一次。

暂不支持：并行派多个子 Agent（`agent` 不在并行名单里，串行执行）；带检查点的后台任务里派子 Agent（子 Agent 的中间步骤没有检查点，所以 `runCheckpointed` 不开放这个工具）；SDK（`HaoRuntime`）尚未接入。效果还没有真实模型数据。

