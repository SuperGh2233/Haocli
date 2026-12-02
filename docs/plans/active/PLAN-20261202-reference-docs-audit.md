# PLAN-20261202：对照参考文档的差距审计与后续开发方案

状态：draft（只做审计和规划，不改代码；等用户确认优先级后再开工）
日期：2026-12-02

## 1. 为什么做这件事

`docs/cankao/` 下有 5 篇整理好的参考文档，来源是对 Claude Code 的拆解。本文把其中 4 篇和 Hao CLI 现有代码逐项对照，列出“已经有、只有一部分、还没有”，再排出后续开发顺序。第 5 篇多 Agent 的对照已在 `PLAN-20261201-multi-agent-v2.md` 里做过，这里只补它和其他模块的衔接。

| 参考文档 | 主题 |
|---|---|
| `Claude_Code_五层上下文压缩机制与Haocli架构设计.md` | 五层压缩、触发线、恢复、熔断 |
| `CLAUDE_MD_AGENTS_MD_指令体系与Haocli设计.md` | 指令分层、路径规则、冲突治理 |
| `Agent_Skill_System_架构整理与Haocli设计.md` | Skill 渐进加载、状态、Hook、度量 |
| `Opus5_系统提示词拆解与Haocli架构设计.md` | 长期记忆、并发更新、记忆安全、工具路由、思考深度 |
| `Claude_Code_Multi_Agent_架构整理.md` | 多 Agent（已单独规划） |

## 2. 怎么对照的，以及这份审计的局限

- 读了每篇“第二部分”里的实施路线、模块边界和失败恢复章节，没有逐字读完全文。
- 代码一侧用文件清单和关键字查找确认“有没有”，没有逐行审查实现质量。
- 标“未核实”的地方是只看了类名或常量，没读逻辑。动手前要先读代码。
- 没有调用真实模型，也没有跑评测（评测暂停，见 AGENTS.md）。
- 参考文档里的数字（阈值、行数）是 Claude Code 的参数，不能直接当成 Hao CLI 的配置。

## 3. 差距清单

状态含义：已有 = 功能基本对上；部分 = 有雏形但缺关键点；没有 = 没找到对应实现。

### 3.1 上下文压缩

| 参考文档的要点 | 状态 | Hao CLI 现状 |
|---|---|---|
| 大结果落盘，消息里留预览和路径 | 已有 | `ToolResultOffloader`，写入 `.haocli/tool-outputs/` |
| Snip：模型选消息，本地执行删除 | 已有 | `snip_context` 工具 + `ContextPruning.snipCandidates` 已有。候选只来自读取类工具白名单（`read_file`、`grep_code` 等），`agent` 不在名单里，所以子 Agent 结果不会被 Snip。（首版审计误写成“没有保护”，阶段 A 开工读代码时更正；待审批、未解决错误这类状态是否需要单独保护仍未核实） |
| Micro-Compact：空闲后清理可重取的旧工具结果 | 部分 | 60 分钟空闲触发、保留最近几条已有。实际生效的是 `ContextPruning.clearResults`，只清白名单里的可重取工具（`read_file`、`grep_code`、`execute_command` 等），`agent` 不在内，是安全的。旧的 `ToolResultClearer` 是黑名单写法（`exclude` 默认空），主流程目前没有调用它，但紧急压缩路径还留着；阶段 A 给它加了固定不清理名单。可重建性仍是按工具名写死的白名单，没有统一声明 |
| Context Collapse：90% / 95% 读时投影 | 已有 | `ContextCompactionHook`（`COLLAPSE_AT=90`、`STRONG_COLLAPSE_AT=95`），原始记录不改 |
| Auto-Compact 全量摘要 + 会话记忆摘要 | 已有 | `AutoCompactionManager`、`SessionMemoryCompactor` |
| Collapse 与 Auto-Compact 互斥 | 未核实 | 文档建议二选一。Hao CLI 里 90% 投影、摘要是后备，两者怎么衔接要读代码。评测暂停，没有对照数据，先不改 |
| 摘要失败的熔断（连续失败 3 次停止重试） | 没有 | 没找到熔断计数。`ContextCompactionHook` 有“上下文又涨了一截才重试”（`retryGrowth`），能防止每轮都重试，但不是熔断 |
| 递归守卫（压缩请求不再触发压缩） | 没有 | 没有请求来源标签（文档里的 `QuerySource`）。目前靠调用路径隔离，未核实是否有漏洞 |
| 压缩并发保护（Session 版本号） | 没有 | 子 Agent 不碰主对话历史，现在风险低；做 Coordinator 前要重新评估 |
| 压缩后恢复文件、Skill、计划状态 | 已有 | `ContextRecovery` 恢复文件、Skill、已加载的延迟工具、计划里的当前和待办任务 |
| **压缩后恢复异步任务（后台子 Agent）状态** | **没有** | `ContextRecovery` 里没有子 Agent 相关内容。压缩后模型可能不知道有哪些子 Agent 在跑、哪些结果还没读。文档 §4.8、§13.3 明确要求 |

### 3.2 项目指令（AGENTS.md / HAO.md）

| 要点 | 状态 | 现状 |
|---|---|---|
| 根指令启动时加载、支持 `@` 导入、限体积 | 已有 | `ProjectMemoryLoader`，24,000 字符上限，有导入深度和环检测 |
| 子目录指令惰性加载 | 已有 | `NestedProjectMemory` + `NestedMemoryHook` |
| 路径作用域规则（`.claude/rules/` 里按文件路径匹配） | 没有 | 没有 rules 目录的加载逻辑 |
| 规则 Token 统计 | 未核实 | `/context` 有总量，没看到按规则拆分 |
| 规则冲突检测 | 没有 | 只有长期记忆有冲突检测（`MemoryConflictDetector`），指令文件没有 |
| 指令效果评估 | 没有 | 评测暂停，暂不做 |

### 3.3 Skill 系统

| 要点 | 状态 | 现状 |
|---|---|---|
| 清单常驻、正文按需加载、引用资源按需读 | 已有 | `SkillIndexFormatter`、`load_skill`、`SkillReferences`、`LoadedSkillMessages` |
| 清单预算 | 已有 | 最多 20 个、单条描述 500 字、整段 4096 字符 |
| 按任务相关性筛选清单 | 部分 | `TaskRelevance` 关键词打分排序。文档强调 description 是触发入口，要有写法规范和检查，目前没有 |
| Skill 状态与首次配置 | 部分 | `SkillStateStore` 只存“禁用”和“信任哈希”，没有首次配置、持久数据目录 |
| 经验写回（Gotchas 积累） | 部分 | `save_skill_reference` 只写 `references/**.md`，有安全边界；没有“从失败里提炼候选”的流程（`ExperienceConsolidator` 针对记忆，不针对 Skill 引用，未核实） |
| 激活期间的临时 Hook | 没有 | 文档把它排在 P3。有 `allowed-tools` 之类的需求也先不做（用户已定） |
| 使用埋点与触发不足分析 | 没有 | 没有任何遥测。评测暂停时可以只做本地计数，不涉及模型 |
| Marketplace 与依赖管理 | 没有 | 文档排在最后，不做 |

### 3.4 长期记忆、工具路由、思考深度

| 要点 | 状态 | 现状 |
|---|---|---|
| 文件化长期记忆、先目录后正文 | 部分 | `LongTermMemory`、`MemoryRetriever` 有检索；“精简目录 + 按需读正文”两层是否存在未核实 |
| 记忆写入标来源、待核实 | 部分 | 有 `verification_pending`、`withLastVerifiedAt`；用户明确表达和模型推断是否分开存放未核实 |
| 并发修改保护 | 部分 | `withStorageLock`：加锁后重新读取再写回，能防覆盖。没有版本号乐观锁，也就没有“冲突后让模型重读再改”的流程 |
| 记忆当数据不当指令；外部内容后暂停自动写入 | 已有 | `ExternalContextTracker`，AGENTS.md 已写明 |
| 去重和冲突检测 | 已有 | `MemoryDeduplicator`、`MemoryConflictDetector` |
| 工具元数据（能力、风险、副作用、是否需确认） | 部分 | `Tool.readOnly()` 只有“只读”一项。没有副作用、风险等级、结果可重建性。这也是 3.1 里“可重建分类”缺的前提 |
| 工具路由（专用工具优先于通用工具） | 部分 | 提示词里有读代码顺序约定；延迟加载有 `DeferredTools`。没有统一的路由规则表 |
| 按任务难度调整思考深度 | 未核实 | `ModelProfile` 里有思考相关配置，是否按任务调整未读 |
| 遥测与对照评测 | 没有 | 评测暂停 |

## 4. 从差距里得到的结论

1. 压缩五层的主体已经齐了，缺的是“失败熔断、异步任务恢复”这类可靠性收尾。其中**压缩后不恢复子 Agent 状态**是 1c 之后最实在的缺口：摘要之后模型不知道有哪些后台子 Agent 在跑、有没有未读通知。（首版曾判断“子 Agent 结果会被清理或 Snip”，核对代码后发现实际压缩路径用白名单，已经安全，此判断已更正。）
2. 3.1 的“可重建分类”和 3.4 的“工具元数据”是同一件事：给 `Tool` 加一个声明“结果能不能重新取回”的属性，比按工具名写排除名单可靠。
3. 指令系统缺“路径作用域规则”和“冲突检测”，但 Hao CLI 已有子目录惰性加载，优先级低于上面两项。
4. Skill 和记忆系统多数已有，剩下的是度量和版本化，都依赖评测或埋点，适合放后面。
5. 参考文档里的压缩参数是 Claude Code 的口径，Hao CLI 不照搬；任何阈值调整都需要评测数据，现在评测暂停，所以只做不依赖阈值的结构性修补。

## 5. 后续开发方案（建议顺序）

每一项独立成阶段，各自走“写文档 → 实现 → 离线测试 → 你提交”，不开真实模型评测。

### 阶段 A：子 Agent 与压缩衔接（已实现，待用户提交）

- 范围（按读完代码后的实际情况收窄）：
  1. `ContextRecovery.Scope` 增加可选的第三项“子 Agent 状态”，压缩摘要后在恢复段里写入 `subAgents`：编号、类型、状态、是否后台、简短标签、恢复次数、未读指令数；没完成的在前，已结束的按最近在前，最多 6 行；还有没读的完成通知时最前面加一行数量。数据由 `AgentRegistry.describeForRecovery` 现取，不让摘要模型推断，也不放结果正文。只有主 Agent 接了这一项，子 Agent 自己的压缩不带。
  2. `ToolResultClearer` 增加固定不清理名单（`agent`、`send_message`、`stop_agent`），不受配置影响。
  3. 增加回归测试，证明投影清理（`ContextPruning.clearResults`）和 Snip 候选都不会动这三个工具的结果。
- 没做：给 `Tool` 接口加“可重建性”声明。现有白名单已经够用，加接口会改所有工具实现，收益不足；等阶段 F 做工具元数据时再统一。
- 没做：压缩阈值、磁盘持久化。
- 验收（离线单测）：`ContextRecoveryTest`、`ToolResultClearerTest`、`AgentRegistryTest`、新增的 `ContextPruningSubAgentTest` 通过，压缩相关原有测试不增加新失败。
- 依赖：1c 已提交。

### 阶段 B：压缩可靠性收尾（已实现，待用户提交）

- 范围（读完代码后收窄）：
  1. 熔断：`ConversationContext` 记录自动摘要的连续失败次数（摘要返回 false 或抛运行时异常都算），达到 3 次后自动触发直接跳过、不再请求模型；任何一次摘要成功或手动 `/compact` 成功后清零。`ContextCompactionHook` 在刚好熔断时提示一次；`/context` 显示“自动摘要熔断: 连续失败 n/3”。
  2. 紧急摘要（上下文溢出后触发）不受熔断限制，因为不摘要就发不出请求。
  3. 递归守卫：摘要进行期间再次触发摘要会被挡住。摘要请求本来就不经过 `AgentLoop` 和压缩钩子，现有路径没有找到递归入口，所以只加了会话内的“正在摘要”标记，没有给请求加来源标签（`QuerySource`），改动面太大、收益不明。
- 没做：Session 版本号。子 Agent 不碰主对话历史，现在没有并发修改入口。
- 验收（离线单测）：`SummaryBreakerTest` 3 项（熔断后不再调用模型、紧急摘要不受限且成功后清零、摘要不嵌套）加上原有压缩相关测试通过。

### 阶段 C：Coordinator 模式（已实现，待用户提交）

- 按 `PLAN-20261201-multi-agent-v2.md` §4 实现，实现细节和三处与设计稿的不同写在那份文档的 §12。
- 与压缩的衔接：阶段 A 已让压缩后恢复段保留子 Agent 状态、结果不被清理，协调者靠它在长任务里继续知道各 worker 的情况，不需要额外代码。
- 验收（离线单测）：`CoordinatorModeTest` 3 项、`CliCommandParserTest` 新增 1 项，子 Agent 相关原有测试通过。

### 阶段 D：路径作用域规则（已实现，待用户提交）

- 范围（读完代码后收窄）：
  1. 新增 `ProjectRules`：项目里 `.haocli/rules/*.md`，可选 frontmatter `paths`（行内 `[a, b]` 或 `- a` 列表，glob 相对项目根；不含 `/` 的写法按任意目录匹配）。模型读写的文件匹配到规则时，规则经 `NestedMemoryHook` 注入一次，沿用子目录 `HAO.md` 的内部消息和“从历史推出已注入集合”的做法，压缩后会重新注入；没写 `paths` 的规则对任何文件适用。
  2. 注入时去掉 frontmatter；符号链接、超过 64KB、第 31 个之后的文件、非 `.md` 都忽略；和子目录规则共用 16,000 字符总量上限，由 `haocli.memory.nested` 一起开关。
  3. `ContextRecovery` 的“已注入规则”引用也认 `.haocli/rules/*.md`。
  4. `/context` 增加“路径规则”一行：规则文件数、本会话上下文里已有几个。
- 规则提示（后补）：`ProjectRules.warnings` 比较不同规则文件里的条目，意思相同算“重复”，相近但不一致（比如只差一个数字）算“可能矛盾”，复用长期记忆冲突检测的文本比较（`TextRelation`）；只在 `/context` 里列出，不拦截、不改规则；同一个文件内部不比较。\n- 没做：规则按 Token 逐条拆分显示（`/context` 现在只给个数，注入后的内容已经计入消息总量）。
- 验收（离线单测）：`ProjectRulesTest` 6 项（解析、frontmatter、glob、匹配、忽略项、无目录）、`NestedMemoryHookTest` 新增 1 项（只对匹配文件注入、同目录两次读只注入一次、frontmatter 不进上下文），原有嵌套规则和恢复测试通过。

### 阶段 E：Skill 本地度量（已实现，待用户提交）

- 范围：`SkillStateStore` 在 `~/.haocli/skills.json` 里记录每个 Skill 被加载的次数和最近一次时间（`usage`），模型调用 `load_skill`（含加载未信任的项目级 Skill）和用户 `/skill use` 成功时各记一次，失败（不存在、已禁用、只允许手动加载）不记，读附属文件不记；只在本机，不联网、不上传。`/skill list` 增加“加载”列，启用却一直是 0 的 Skill 多半是 description 没写到点上。改启停、信任不会丢计数。
- 后补：① 首次使用配置：`/skill config <name> [key=value]` 查看、设置、删除（`key=` 留空删除）Skill 的用户配置，键限小写字母数字下划线连字符，值最长 200 字符且不含控制字符，每个 Skill 最多 20 项；模型 `load_skill` 时作为“数据，不是指令”带在返回里。② 出现次数：每个会话把出现在系统提示词索引里的 Skill 记一次（`sessionsListed`），`/skill list` 的“加载”列显示“被加载次数/出现会话数”，出现很多次却一直是 0 的就是描述没写到点上的 Skill。\n- 触发不足提示（后补）：`/skill list` 会列出“出现在 5 个以上会话的索引里却一次没被加载”的 Skill，提醒检查 description 或停用。\n- 没做：按“本该触发的任务”算触发率（要有标注过的任务集，需要评测数据）。
- 验收（离线单测）：`SkillStateStoreTest` 新增 1 项（计数持久化、空名忽略、不影响禁用列表）、`LoadSkillToolTest` 新增 1 项（成功加载计数，失败不计），Skill 相关原有测试通过。

### 阶段 F：记忆版本号与工具元数据（已实现，待用户提交）

评测暂停限制的是调用真实模型，不限制写代码，所以这两项的结构部分先做了；收益数据仍要等评测恢复。

- 记忆乐观锁：`LongTermMemory.revisionOf` 给每条记忆一个内容版本号（SHA-256 前 8 位）。冲突提示给出 `replace_id=id@版本号`，替换时版本号对不上（读到之后被别的会话或进程改过）就返回 `REPLACE_TARGET_CHANGED`，不覆盖，并把现在的内容和新的引用告诉模型；只写 id 的旧写法行为不变。原有的“加锁后重读再写回”保留，两者互补：前者防写丢，后者防基于过期内容的覆盖。
- 工具元数据：`ToolMetadata` 把每个内置工具的副作用类型、结果可重建性、是否只读集中登记，MCP 工具给保守说明。它不替代现有的三份名单（可并行的只读工具、压缩可清理的旧结果、协调者可用工具），而是用 `ToolMetadataTest`、`ContextPruningMetadataTest` 检查三份名单彼此一致：新增内置工具没登记会失败；可清理名单里不能有不可重建的结果；协调者名单必须等于“只读 + 派活”。
- 工具路由（后补）：`ToolRoutingHook`。模型用 `execute_command` 单独跑 `cat` / `head` / `tail` / `grep` / `rg` / `find` / `ls` 时，追加一条内部提示建议改用 `read_file` / `grep_code` / `glob_files` / `list_dir`（有路径围栏、不用确认、压缩时可清理）。每种专用工具一个会话只提示一次（从历史推出）；带管道、重定向、拼接的命令不算；只提醒不拦截，不改工具结果；提示算内部消息，不计入用户轮次；`-Dhaocli.tool.routing=off` 关闭。没有改成“按元数据生成的完整路由表”：没有评测数据说明那样更好。
- 没做：自适应思考深度。`ModelProfile` 里的思考相关配置是按模型配的，按任务难度动态调需要评测来调规则。
- 验收（离线单测）：`MemoryConflictTest` 新增 2 项（版本对不上拒绝并保留对方修改、旧写法不变），`ToolMetadataTest` 4 项，`ContextPruningMetadataTest` 2 项。

### 明确不做

- Skill 激活期间的临时 Hook、`allowed-tools`、Marketplace、Skill 依赖管理。
- Collapse 与 Auto-Compact 改成互斥（没有评测数据）。现状：两层本来就能分别用 `--harness-disable context.collapse` / `context.summary` 关掉，想只留一个的用户可以自己选；默认两者都开不变。
- 修改任何压缩阈值。
- 真实模型评测、Docker、真实模型调用。

## 5.1 评测设计（只设计，未执行）

下面几项都要用真实模型对照才能下结论，而 `AGENTS.md` 规定评测暂停，所以只写设计，不写评测代码，也不调用模型。开跑前由用户指定“哪一步、跑多少次、Token 预算上限”。通用约束沿用 `AGENTS.md`：不重复跑挑最好的、不只挑部分题、不自动重试；结果只记录，不对外说成正式榜单。

| 要验证的事 | 假设 | 对照组 | 指标 | 任务来源 |
|---|---|---|---|---|
| 路径规则和子目录规则（阶段 D） | 规则按需注入后，违反项目约定的修改变少，Token 比全塞根文件少 | A：约定全放根 `HAO.md`；B：同样内容放 `.haocli/rules/` 带 `paths` | 违反约定的次数、总 Token、任务完成率 | 建一个小 monorepo 夹具，每个子目录各有 2–3 条可机械检查的约定（命名、禁用 API） |
| 工具选择提示（`ToolRoutingHook`） | 提示后用 `execute_command` 读文件的次数下降，任务结果不变 | A：关（`-Dhaocli.tool.routing=off`）；B：开 | `execute_command` 读类调用占比、总工具调用数、完成率 | 需要多次读文件的代码理解题 |
| Skill 触发率 | description 按文档写法改写后，该用时加载的比例上升 | A：原 description；B：改写后（写清“什么时候用”） | 加载率 = 该触发的任务里加载了的比例，误触发率 | 每个 Skill 标注 10 个“该触发”、10 个“不该触发”的任务 |
| 压缩熔断与子 Agent 恢复（阶段 A、B） | 压缩后模型还能继续使用后台子 Agent；摘要失败不再反复烧调用 | A：恢复段不含子 Agent 状态（旧版本）；B：现版本 | 压缩后任务连续性（是否重复派同样的子 Agent）、摘要调用次数 | 长任务脚本：派 2 个后台子 Agent 后触发压缩 |
| Collapse 与 Auto-Compact 是否互斥 | 两者同开会出现重复压缩或信息丢失 | A：都开（默认）；B：只开 collapse；C：只开 summary（用 `--harness-disable`） | 压缩次数、任务连续性、Token | 超长上下文任务（需要多轮读大文件） |
| 自适应思考深度 | 简单任务降低思考深度不影响结果、省 Token | A：固定深度；B：规则分级 | 完成率、Token、耗时 | 难度分层的任务集（简单查询 / 多文件修改 / 调试） |
| 协调者模式（阶段 C） | 复杂任务上协调者拆分比单 Agent 完成率高或成本相当 | A：普通主 Agent；B：`/coordinator on` | 完成率、Token、独立验证发现的问题数 | 需要“调研—实现—验证”的多步任务 |

**成本估计**：每个对照组每题按一次完整对话算，具体 Token 以所选模型和题数为准，开跑前由用户确认上限；上面每一项都可以单独批准，互不依赖。

**不进评测的**：Skill 临时 Hook 和 Marketplace 不是靠指标能判断的，属于产品决定；请求来源标签和 Session 版本号目前没有需要它们的复现场景，出现复现后再立项。

## 6. 风险

- 阶段 A 的恢复段增加 `subAgents` 后，`MAX_JSON_CHARS`（1400）会被更多内容占用，文件、Skill 等引用可能因此被挤掉；`subAgents` 排在文件之前，限制为 6 行。
- 阶段 B 的“来源标签”要穿过 `LlmClient` 请求，范围可能比预想大；开工前先读代码，必要时缩成“压缩路径内部加布尔守卫”。
- 本审计有“未核实”项，具体动手时以代码为准，必要时回来改这份文档。

## 7. 需要用户决定的事

1. 是否同意阶段 A 作为下一步（建议）。
2. 阶段 C（Coordinator）放在阶段 B 之前还是之后。建议之后。
3. `docs/cankao/` 目前是未跟踪目录。按文档布局规则，外部资料应放 `docs/reference/`。是否改名，由你决定；我不会擅自移动。

## 8. 修订记录

- 2026-12-02：首版，只做审计和规划。
- 2026-12-02：新增 5.1 评测设计（只设计，未执行）。
- 2026-12-02：补做工具选择提示（`ToolRoutingHook`）和 Skill 触发不足提示。\n- 2026-12-02：补做阶段 F 的结构部分（记忆版本号、工具元数据）、规则提示、Skill 首次配置和出现次数统计。\n- 2026-12-02：阶段 C 实现（Coordinator）。
- 2026-12-02：阶段 E 实现（Skill 本地加载计数）。
- 2026-12-02：阶段 D 实现（路径规则）。
- 2026-12-02：阶段 B 实现（熔断 + 嵌套守卫）。
- 2026-12-02：开工阶段 A 时读代码，更正“子 Agent 结果会被清理或 Snip”的判断，阶段 A 收窄并实现。
