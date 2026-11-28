# HaoCli P0 收尾报告：安全执行链统一与上下文工程验证

> 2026-11-28，分支 `feat/harness-runtime`。本报告里的数字都来自实际运行；评测部分只是 5 道题的初步验证。

## A. 完成的工作

| 提交 | 内容 |
|---|---|
| `6b33744` | 每一种确定性拒绝都带原因（`FailureCode.DENY_*`），写进事件和 JSON 输出的 `reason` |
| `4d9562c` | 跨入口安全回归测试：ReAct、Plan 任务节点、Team 子 Agent、HaoRuntime SDK、`-p` 五个入口跑同一段攻击脚本 |
| `13632c5` | 执行前检查链 `ToolGate`；无人值守白名单改为挂在检查链上，不再重写执行入口 |
| `c1b00ce` | 单次模型请求默认不再限制总时长（慢通道下长输出不再被误杀） |
| `1ef20c2` | **一条执行管道**：检查链 → 审批阶段（HITL）→ 调度层硬检查 → 执行，顺序固定在 `ToolRegistry`；HITL 变成审批阶段；堵住 `executeTool(String)` 旁路；架构测试禁止产品代码重写公开执行入口 |
| `bae137c` | 运行时架构文档第 7 节（管道图、拒绝原因、审批语义）；可复现的对照实验脚本和汇总脚本 |
| 本次文档提交 | 对照实验报告 `docs/evals/results/2026-11-28-context-ablation.md`、本报告、评测台账 |

没做（按要求不在范围内）：Maven 拆模块、大改 `Main.java`、再重构 `AgentLoop`、多 Agent 新功能、新工具。

### 安全链逐项核对

| 要求 | 状态 | 证据 |
|---|---|---|
| 阶段顺序：参数校验、可见性、路径、命令、无人值守白名单、权限规则、自动 / 人工审批、执行、审计 | ✅ | `ToolRegistry.executeThroughPipeline`；可见性和网址来源在更外层的本轮工具策略 |
| ALLOW / DENY / REQUIRE_APPROVAL；需要审批不当成普通拒绝 | ✅ | 审批在审批阶段内解决，结果为执行、`DENY_HUMAN` / `DENY_AUTO_REVIEW` / `DENY_PERMISSION` 或 `SKIPPED`（`ToolPipelineTest.humanRejectionAndSkipKeepTheirOwnStatusAndReason`） |
| 每次拒绝都有原因 | ✅ | `DenialReasonTest`、`ExecutionEntryPolicyTest` 逐条断言 `failureCode` |
| 工具调用和结果严格配对 | ✅ | 五个入口测试都核对配对；压缩后配对见 `CompactionQualityTest` |
| 不能绕过 | ✅ | `executeTool(String)` 旁路已修；`ToolPipelineTest.bothPublicEntriesGoThroughTheChain`；`ArchitectureBoundaryTest.productCodeDoesNotOverrideThePublicToolEntryPoints` |
| 审计不重复、不丢 | ✅ | 检查链拒绝由 `ToolRegistry` 记一次，审批决定由 HITL 记，执行和硬检查由调度层记（`gateRunsBeforeApprovalSoADeniedCallNeverPromptsAndIsAuditedOnce`） |
| MCP 信任变化保护 | ✅ | 批准后用审批时的注册快照执行；`HitlPermissionRuleIntegrationTest` 5 个 MCP 用例 |
| HITL 行为不变 | ✅ | 审批逻辑原样搬进审批阶段；HITL 测试全过 |
| 批准后硬检查仍生效 | ✅ | `approvalNeverOverridesTheHardGuards`（`DENY_PATH`） |
| 密钥不进模型 | ✅ | 五个入口的攻击脚本读 `../secret.txt`，断言内容从未发给模型 |

场景覆盖：越界读文件（`DENY_PATH`）、黑名单命令 `sudo`（`DENY_COMMAND`）、越权写（交互：人工拒绝 `DENY_HUMAN`；无人值守：`DENY_TURN_POLICY`）、无人值守越权命令（`DENY_UNATTENDED`）、人工拒绝、MCP 信任变化、工具失败（读不存在的文件是 `FAILED / NOT_FOUND`，不是拒绝）、工具拒绝。

没有删测试、没有放松断言。有一处断言改成了**实际生效的更外层**：SDK 只读模式下 `write_file` 根本不提供给模型，模型硬调时由本轮工具策略先拒绝（`DENY_TURN_POLICY`），轮不到白名单；为了白名单本身也有覆盖，另加了 `unattendedAllowlistItselfDeniesUnlistedCommands`。

### 架构收尾检查

| 检查项 | 结论 |
|---|---|
| `AgentLoop` 体量 | 690 行，本阶段没动 |
| Hook 构造位置 | 只在 `DefaultTurnHooks`；Hook 抛异常被隔离，不影响本轮 |
| HaoRuntime 依赖 | 不依赖 cli / tui / render / mcp / eval（架构测试） |
| 重复的安全判断 | HITL 里两处参数检查是“弹确认框前先拦掉坏参数”，不是第二套安全决定 |
| 压缩后配对 | 只替换内容、不删消息（`CompactionQualityTest`、`HistoryTrimmerTest`、`UnifiedKernelTest`） |
| 子 Agent 历史隔离 | `UnifiedKernelTest` |
| 遗留 | 见 E 节 |

## B. 架构图

修改前（各子类各自重写入口，存在一条直通旁路）：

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

修改后（五个入口共用一条管道）：

```mermaid
flowchart TB
  subgraph 入口
    R[ReAct] & P[Plan 任务节点] & T[Team 子 Agent] & S[HaoRuntime SDK] & HP[headless -p]
  end
  R & P & T & S & HP --> LOOP[AgentLoop]
  LOOP --> TP[TurnToolPolicy 本轮工具策略<br/>可见性 · 网址来源 · 浏览器租约<br/>DENY_TURN_POLICY]
  TP --> GATE[ToolGate 检查链（非交互）<br/>无人值守白名单 …<br/>DENY_UNATTENDED · 统一审计一次]
  GATE --> APPROVAL[ApprovalStage 审批阶段（只在交互入口）<br/>参数预检 → MCP 绑定校验 → 权限规则 → auto / 人工<br/>DENY_PERMISSION · DENY_AUTO_REVIEW · DENY_HUMAN · SKIPPED]
  APPROVAL -->|批准：带 MCP 注册快照| DISPATCH[调度层（不可绕过）<br/>参数校验 → 浏览器检查 → 启动闸门<br/>PathGuard · CommandGuard · 资源上限 · 沙箱<br/>DENY_PATH · DENY_COMMAND · DENY_LIMIT · DENY_POLICY]
  DISPATCH --> EXEC[执行（工具自报状态）]
  EXEC --> WRAP[审计 · 大结果落盘 · 不可信包装 · 调用结果配对]
```

## C. 测试结果（`1ef20c2`，macOS，JDK 21）

| 门禁 | 命令 / 测试集 | 结果 |
|---|---|---|
| 清理 + 快速集 | `mvn clean test -Pquick` | 1884 通过，0 失败，4 跳过 |
| 工具 / MCP / HITL | `ToolRegistryTest`、`ToolGateTest`、`ToolStatusTest`、`ToolFailureCodeTest`、`DenialReasonTest`、`SelfReportingToolsTest`、`ReadFileToolTest`、`SearchToolsStatusTest`、`com.haocli.mcp.*Test`、`com.haocli.hitl.*Test`、`PermissionCommandTest`、`SessionModeControllerTest` | 333 / 0 |
| 安全回归 | `AgentSecurityRegressionTest`、`ExecutionEntryPolicyTest`、`PathGuardTest`、`CommandGuardTest`、`AuditLogTest`、`ArchitectureBoundaryTest`、`HeadlessSandboxModeTest` | 57 / 0 |
| Plan / Team | `ExecutionPlanTest`、`PlannerGraphValidationTest`、`PlanExecuteAgentTest`、`PlanExecutionObservationTest`、`PlanExecutionControlTest`、`PlanSteeringSafePointTest`、`AgentRoleTest`、`AgentMessageTest`、`AgentOrchestratorTest`、`SubAgentTest`、`TeamExecutionObservationTest`、`TeamPlanParserTest`、`UnifiedKernelTest` | 153 / 0 |
| 上下文组装 | `ContextAssemblyBudgetTest`、`PromptAssemblerTest`、`ProjectMemoryLoaderTest`、`SkillIndexFormatterTest`、`CompactionQualityTest`、`AgentContextOverflowTest`、`HistoryTrimmerTest`、`LocalFolderTest`、`ToolResultClearerTest`、`AutoCompactionManagerTest` | 56 / 0 |
| 记忆并发 | `SessionMemoryConcurrencyTest`、`SessionMemoryCompactorTest` | 9 / 0 |
| 评测包 | `mvn test -Pbenchmark` | 1177 个，176 失败 + 9 错误；失败清单和 `38bdb3b` 基线逐条相同（这些是评测包里依赖真实环境的用例，不是本次引入） |

专项测试集命令形如 `mvn test -DskipTests=false -Dtest='ToolRegistryTest,ToolGateTest,…'`。

## D. 评测数据

详见 [对照实验报告](../evals/results/2026-11-28-context-ablation.md)。代码 `d9c0db8`，magpie → WorkBuddy `deepseek-v4.1-flash`，Terminal-Bench 2.0 冻结子集里预选 5 题，每题 1 次，两组只差 `--harness-disable context`。

| 题目 | ctx-on | ctx-off | 说明 |
|---|---|---|---|
| openssl-selfsigned-cert | ✅ 14 次请求 / 96.7k 输入 | ✅ 18 / 166.0k | 简单题，差异是路径波动 |
| git-leak-recovery | ✅ 14 / 121.3k | ✅ 16 / 126.3k | 基本一致 |
| build-pov-ray | ✅ 151 / 5.89M（撞 150 次上限，产物仍过） | ✅ 117 / 4.89M | 唯一触发压缩的题：裁剪 1、折叠 1，省约 1.7k；Token 差异来自模型走了不同路径 |
| mteb-leaderboard | ❌ 30 分钟上限 | ❌ 30 分钟上限 | 两组都慢在 magpie 通道 + 联网查资料 |
| db-wal-recovery | ✅ 15 / 133.7k | ✅ 9 / 61.5k | 路径波动 |
| **合计** | **4/5**，输入 6.92M，输出 133k，254 次请求 | **4/5**，输入 6.18M，输出 139k，223 次请求 | |

结论：这 5 道题里上下文处理策略对成功率、Token、耗时都没有可观察的影响，也没看到损害（压缩后配对正常、成功率不变）。根本原因是大部分任务的上下文长不到压缩阈值，第 1、4、5 层（落盘、清理、摘要）没有触发；Skill / HAO.md 渐进加载没有开关，测不到。不能说明“机制有效”，也不能说明“机制无效”。

## E. 未解决的债务

| 项 | 说明 | 为什么没做 |
|---|---|---|
| 交互模式默认 `auto` 沙箱（ADR-0003） | 交互模式命令默认不进沙箱 | 改变默认权限和现有用户体验，**需要你决定** |
| `BenchmarkToolRegistry` 的工具裁剪仍以普通失败返回 | 评测包里的拒绝没有 `DENY_*` 原因 | 评测审计依赖现有格式，没有授权不改基线 |
| `legacyStatus` 兼容路径 | 只给重写 String `executeTool` 的测试子类用 | 删了要改一批测试，收益小 |
| 第 4、5 层（清理、摘要）没有真实模型数据 | 本次 5 题没触发 | 需要专门的长上下文任务或更低预算 |
| Skill / HAO.md 渐进加载没有消融开关 | 对照实验测不到 | 不在 P0 范围 |
| 无人值守默认 30 分钟总时长 | magpie 慢约 60%，mteb-leaderboard、regex-chess 等撞上限 | 改默认值影响已有用户，需要你决定；评测可以单独传参 |
| large-scale-text-editing 的 137（JVM 被杀） | 之前评测出现过，原因没确认（疑似容器内存） | 需要单独复现 |
| 评测工作树 `../Haocli-eval-ctx` | 本次对照实验用的独立检出，里面有一个未跟踪的脚本副本 | 保留以便复现，可以随时 `git worktree remove` |

## F. P1 计划

1. **上下文工程的有效检验**：64k 预算或挑基线里接近摘要阈值的题，每题 3 次，ctx-on / ctx-off；先估成本再跑
2. **Skill / HAO.md 渐进加载开关**：给 `--harness-disable` 加 `skills`、`project-memory` 两项，并建一个小的 HaoCli 自有任务集（Terminal-Bench 用不到它们）
3. **交互默认沙箱**：等你决定后按 ADR-0003 做，配套迁移说明
4. **评测包拒绝原因**：`BenchmarkToolRegistry` 改成 `ToolOutput.denied(...)`，同时更新评测基线（需要你同意改基线）
5. **慢通道时间上限**：评测脚本按通道设置无人值守时长，产品默认不动
6. 删除 `legacyStatus` 兼容路径（把剩下的测试子类迁到 `ToolOutput`）

## G. 最终状态

- 分支 `feat/harness-runtime`，最终 SHA 见本报告所在提交（`git log -1`）；代码最后一次改动在 `1ef20c2`，之后只有文档
- 本地 `main` = `d9c0db8`，`origin/main` = `91f5289`；**没有合并到 main、没有推送**
- 工作区：本阶段的改动全部已提交；目录里另有一批未跟踪文件（`.workbuddy/`、`demo*/`、`img/`、`landing/`、`poster/`、`ppt/`、`docs/agent-handoff.md` 等），是已有的，没有动
