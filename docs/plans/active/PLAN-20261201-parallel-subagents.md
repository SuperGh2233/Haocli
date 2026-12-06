# 并行只读子 Agent 与自定义 Agent 定义文件 设计方案

> 2026-12-01。状态：**已实现**（见文末"8. 实现状态"）。写法按 `AGENTS.md`：以代码实际行为为准；"已核实"表示读过对应代码，"待核实"表示还没验证。与 Claude Code 的对照来自我对公开文档的印象，没有读过它的源码，细节以官方最新文档为准。

## 1. 现状（已核实）

Haocli 有三种多 Agent 方式：

| 方式 | 入口 | 拆分者 | 并行 |
|---|---|---|---|
| 子 Agent（`agent` 工具） | 主 Agent 的 ReAct 循环里调用 | 模型运行时决定 | **否，串行**（`agent` 不在 `PARALLEL_SAFE_TOOLS`，`ToolRegistry.java:1891`） |
| Plan-and-Execute | plan 模式 | 先出任务 DAG | 同一批次内并行 |
| Team（`AgentOrchestrator`） | team 模式 | 规划者 | 同一依赖批次内并行，默认 2 个 Worker |

子 Agent 的隔离与约束已经做得严（`SubAgentRunner`）：全新上下文、权限只收不放（`TurnToolPolicy.fork()` / `forkRestrictedTo`）、禁止递归、预算挂到父 Agent（`AgentBudget.attachParent`）、写进同一份会话记录（`subagent-N`）。**本方案不改这些**，只补两个缺口：

- **缺口 A**：一轮里模型想同时查三个方向，只能一个接一个跑。
- **缺口 B**：子 Agent 只有 `explore` / `general` 两种硬编码类型，不能由用户定义角色、提示词、工具白名单。

**不在本期范围**：`general`（可写）子 Agent 的并行。多个写入者共用一个工作目录会互相踩文件，需要 git worktree 隔离，单独立项。

## 2. 缺口 A：并行 explore 子 Agent

### 2.1 为什么只放 explore

只读工具没有副作用，并行不会产生写冲突，也不会出现"两个子 Agent 改同一个文件"。`general` 带写权限，并行必须先解决隔离，所以第一版 `agent` 工具的**并行资格按调用的 `type` 决定**：`explore` 可并行，`general` 仍然串行。

### 2.2 现有并行机制带来的三个阻碍（已核实）

并行工具由 `ToolRegistry.executeInParallel` 在线程池 `haocli-tool-executor` 里跑（`:1947`），池大小 `MAX_PARALLEL_TOOLS`，整批受 `toolBatchTimeoutSeconds` 约束（`invokeAll` 超时）。直接把 `agent` 加进 `PARALLEL_SAFE_TOOLS` 会撞上：

1. **启动器绑定是 ThreadLocal**。`subAgentLauncher` 是 `ThreadLocal`（`:165`），只在主线程上绑定。池线程上取到 `null`，`agent` 工具会返回"当前不能派子 Agent"。
2. **`AgentBudget.CURRENT` 也是 ThreadLocal，且计数器没有任何同步**（`AgentBudget.java:62`；文件里没有 `synchronized` / `volatile`）。子 Agent 在池线程上跑，既找不到父预算，多个子 Agent 同时 `recordModelRequest` / `recordTokens` 还会丢更新。`CancellationContext` 是 `InheritableThreadLocal`（`:7`），取消信号能传下去，不用处理。
3. **批次超时**。一个子 Agent 最多 30 轮，很容易超过整批工具的超时；`invokeAll` 超时会把它当超时处理，而子 Agent 还在后台跑。

### 2.3 做法

| 阻碍 | 处理 |
|---|---|
| 启动器 ThreadLocal | 提交任务时在父线程捕获 launcher 和父 `AgentBudget`，池线程执行前重新绑定，结束后恢复。只对 `agent` 工具做，不改其他工具的线程模型 |
| 预算无同步 | 给 `AgentBudget` 的计数更新和 `checkLimits` 加同步（或改原子类型）。这是并行的**前置条件**，要先于放开并行落地并单独测试 |
| 批次超时 | `agent` 调用不受 `toolBatchTimeoutSeconds` 约束，改由子 Agent 自己的轮数上限和父预算的时间上限兜底。并行批次里把含 `agent` 的调用单独走一个不设批次超时的路径（待核实：是否能复用现有 `invokeAll`，或需新增） |

并行度：同一轮里 `agent` 调用的并发数受新属性 `haocli.subagent.max.parallel` 限制，默认 3，超出的排队。

### 2.4 并行带来的次要问题

- **会话记录**：`ConversationLedger.append` 是 `synchronized`（已核实），并发写入安全；每个子 Agent 的 `ConversationContext` 独立，无共享历史。
- **命名**：`SEQUENCE` 是 `AtomicInteger`（已核实），并发下名字不重复。
- **浏览器租约**：`TurnToolPolicy` 的 `browserLeaseCoordinator` 是共享锁（已核实）。并行的 explore 子 Agent 如果都用浏览器会**排队**而不是冲突，这是可接受的行为，文档里写明。
- **工具策略分叉的并发安全**：`fork()` 从父策略复制状态。多个子 Agent 同时 fork 时父策略是否被并发修改，**待核实**；若有问题，在父线程上先 fork 好再交给池线程。
- **进度显示**：`Progress.notice` 经父事件监听器输出，并行时多个子 Agent 的进度会交错。每行已带 `[label]` 前缀，第一版接受交错；不引入缓冲输出。
- **结果顺序**：并行结果按 tool_call 顺序回填，与现有并行工具一致。

## 3. 缺口 B：自定义 Agent 定义文件

### 3.1 目标

用户在项目里放一个 Markdown 文件就能定义新的子 Agent 类型，模型在 `agent` 工具里用 `type=<名字>` 选用，不改 Java 代码。沿用已有的 Skill 机制（`SkillRegistry` 扫描 + frontmatter），不新造一套。

### 3.2 文件格式

位置：项目 `.haocli/agents/*.md`，用户级 `~/.haocli/agents/*.md`（项目覆盖用户同名）。

```markdown
---
name: reviewer
description: 审查代码改动的正确性，只读
tools: read_file, grep_code, glob_files   # 白名单；省略 = 继承 explore 的只读集合
max-turns: 20                             # 省略 = 沿用 haocli.subagent.max.turns
---
你是代码审查员……（正文作为附加的系统提示词，追加在 SubAgentRunner.INSTRUCTIONS 之后）
```

### 3.3 约束（权限只收不放，沿用现有原则）

- `tools` 白名单只能**收窄**：与父策略的可用工具取交集，写了父 Agent 没有的工具直接忽略并在 `/agents` 里标出。
- 默认 `tools` 缺省时取 `explore` 的只读集合，**不是**全部工具；要写权限必须显式声明且受同样的审批（`general` 等价）。
- 不允许声明 `agent` 工具，递归仍禁止。
- 带写工具的自定义类型按 `general` 处理，**不参与并行**（见 2.1）。只读白名单的才可并行。
- 本期**不做** `model:` 字段（子 Agent 换模型）：`SubAgentRunner` 目前共用父 `llm`，换模型牵涉计费、上下文窗口和压缩阈值，另立。

### 3.4 模型怎么发现

`agent` 工具的说明里追加一行索引：`可用类型：explore、general、reviewer（审查代码改动的正确性，只读）`。只放名字和 `description`，正文不进工具说明，保持渐进式披露的原则（与 Skill 索引同理）。类型较多时受上限约束，超出只写数量。

注意：`agent` 工具说明变化会影响提示缓存前缀，所以类型索引在会话开始时确定，**会话内不热更新**。

### 3.5 命令

- `/agents`：列出已发现的类型、来源文件、生效的工具集、被忽略的字段。
- 不提供 `/agents new` 之类的向导，第一版手写文件。

## 4. 落地顺序

1. `AgentBudget` 计数线程安全 + 并发单测（前置，独立可合）。
2. `agent` 工具并行：launcher / 预算重新绑定、批次超时路径、并发度属性、`explore` 才并行的判定。
3. Agent 定义文件：解析、与父策略求交集、索引进工具说明、`/agents`。
4. 文档与 `/context` 展示：并行度、已加载的自定义类型数。

每步都带测试；真实模型评测按 `AGENTS.md` 暂停，不做。

## 5. 测试计划

| 层 | 内容 |
|---|---|
| 单测 | `AgentBudget` 多线程累加不丢更新；并行批次里 launcher 在池线程可用、结束后恢复；`general` 调用仍串行；并发度上限与排队；工具白名单求交集；写了 `agent` 工具被拒；同名项目覆盖用户级 |
| 集成（用假模型） | 一轮发出 3 个 `explore` 调用：结果按顺序回填，父预算等于三者之和，ledger 里三个 `subagent-N` 不重名；其中一个失败不影响另外两个；取消信号能终止所有子 Agent |
| 回归 | 既有 `SubAgentRunner` 串行用例全部保持通过 |

## 6. 风险与取舍

| 风险 | 说明 | 应对 |
|---|---|---|
| 预算超限被并行放大 | 三个子 Agent 同时烧 Token，超限发现有延迟 | 预算检查在每次模型请求前做；接受小幅超出，文档写明 |
| 并行读同一批文件重复花费 | 模型可能派出重叠的任务 | 工具说明里提示"任务要互不重叠"，不做自动去重 |
| 自定义文件的提示词注入 | 项目里的 agent 文件是仓库内容，可能来自不可信来源 | 与 `HAO.md` 同等对待：只收窄不放宽；`/agents` 可见；写权限需显式声明且仍走审批 |
| 与 Team 模式并存 | Team 的成员看不到 `agent` 工具（`:1218` 注释） | 保持不变，两条路径互不影响 |

## 7. 开放问题

- ~~`fork()` 的并发安全~~：已核实，`TurnToolPolicy` 的可变集合都是 `ConcurrentHashMap.newKeySet()` 或 `AtomicBoolean`，分叉时只读父策略，安全。
- ~~不设批次超时的路径~~：已决定复用 `invokeAll`，批次里含 `agent` 调用时改用不带超时的重载。
- 并行度默认 3 是否合适：取决于模型服务的并发限额，未测。

## 8. 实现状态

2026-12-01 按本文实现，**默认开启**（并行可用 `-Dhaocli.subagent.parallel=off` 关闭，自定义类型可用 `-Dhaocli.subagent.definitions=off` 关闭）。

| 部分 | 位置 | 与设计的差异 |
|---|---|---|
| 预算线程安全 | `AgentBudget`：更新、检查和读取都加 `synchronized`，锁序固定为 子预算 → 外层预算 | 与设计一致 |
| 并行放行 | `ToolRegistry.isParallelSubAgent`：按调用的 `type` 判断，explore 和只读的自定义类型可并行；**没有**把 `agent` 加进 `PARALLEL_SAFE_TOOLS` | 设计写的是"加进名单"，实现改了：`readOnlyBuiltinTools()` 直接返回这份名单，加进去会让 explore 子 Agent 自己拿到 `agent` 工具 |
| 线程绑定 | `SubAgentLauncher.propagate`（默认空实现），`SubAgentRunner` 覆盖：在父线程捕获外层 `AgentBudget`，池线程上绑定启动器和预算，结束后恢复 | 设计只说"捕获并重新绑定"，落在接口默认方法上，不改其他工具的线程模型 |
| 批次超时 | 批次里含 `agent` 调用时 `invokeAll` 不带超时 | 同批的其他只读工具（如 `web_fetch`）也因此不受整批超时约束，靠各自的超时 |
| 并发度 | `SubAgentRunner` 里一个公平 `Semaphore`，`haocli.subagent.max.parallel` 默认 3 | 信号量按父 Agent 一轮一个实例，不是全局 |
| 输出 | `notice` 加锁，整行写出 | 设计接受交错，实际只保证不在行中间断开；各行仍带 `[label]` 前缀 |
| 自定义类型 | `tool/AgentDefinitions`（解析、覆盖、索引）、`ToolRegistry.agentDefinitions()`（首次使用时读取并固定，换项目目录重读）、`SubAgentRunner.run` | 与设计一致；无效文件跳过并记入 `problems`；符号链接、超过 32KB 的文件不读；最多 20 个，正文最多 6000 字符 |
| 类型索引 | `agent` 工具说明末尾追加一行，上限 1200 字符 | 与设计一致 |
| `/agents` | `cli/AgentsCommandHandler`，`/context` 多一行 | 与设计一致 |

**浏览器租约**：并行的子 Agent 在另一个线程上跑，而浏览器租约是父线程持有的可重入锁。explore 和默认的只读自定义类型没有浏览器工具，不会去拿租约，所以不会和父线程互锁。自定义类型的 `tools` 里写浏览器工具会让它不是只读类型，走串行路径（和过去的 general 一样在父线程同一线程上）。

**测试**：`ParallelSubAgentTest`（11：三个子 Agent 在栅栏处同时到齐、结果按调用顺序回填、子 Agent 工具列表无 `agent`、general 串行、开关关闭串行、并发度上限、`propagate` 带过去并恢复、8 线程各 2000 次用量累加不丢、自定义类型的工具/提示词/索引/并行与串行、未知类型报错）、`AgentDefinitionsTest`（9）、`AgentsCommandHandlerTest`（2）。

**未做**：`general` 并行（需要 worktree 隔离）、子 Agent 换模型、`/agents new` 向导、子 Agent 续接（SendMessage）。
