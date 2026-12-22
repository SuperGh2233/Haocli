# Claude Code 机制对照：验收与改动

状态：2026-12-22 已复核 `feat/cc-alignment` 的 `8737546` 与补充对照组合后的版本，见[本地验收](../../evals/2026-12-22-closeout.md)。本次只做离线回归，12 月 21 日的记忆读取另有一次真实模型对照，见下文。

依据是对照计划《Hao CLI：Claude Code 机制对照与改动判定》：先核对现有能力，默认行为不变，不为了“层数齐全”改代码。

## 改了什么

| 问题 | 怎么发现的 | 改动 | 默认行为 |
|---|---|---|---|
| 并行步骤改同一个文件时，后写的会悄悄覆盖先写的 | `ConcurrentFileEditTest`：8 个 `ToolRegistry` 同时改同一文件的不同行，修复前第 0 轮就丢修改 | `edit_file` / `write_file` 写盘时持有按真实路径区分的进程级锁；`edit_file` 在锁里重读，内容变了就在最新内容上重新替换，原文不在就报错 | 改了：这是修缺陷，没有并发时行为相同 |
| 落盘预览截在表情符号中间，留下半个字符 | `ToolResultBatchOffloadTest.previewNeverSplitsASurrogatePair`，修复前失败 | 截断点落在代理对中间时往前退一位 | 改了：只影响原来会出错的输出 |
| 一批几条中等大小的中文结果，每条都不到 32,000 字符阈值，合计却超过小窗口预算；第 4 层保留最近 2 条后仍超 | `ContextBatchOverloadTest`：32K 预算、8 个约 2.9 万汉字的读取，下一次请求仍超预算 | 新增整批上限 `HAOCLI_TOOL_OFFLOAD_BATCH_MAX_TOKENS`（按估算 Token 计，不和字符混比），超限时从最大的结果起逐条落盘 | **没改**：默认 0 = 不限制 |

## 只补了测试的（现有实现已满足）

- 子 Agent 权限上限：只读子 Agent 硬调 `execute_command` 写不进文件，工具列表只有只读内置工具（没有 Shell、没有 `mcp__*`）；父 Agent 这一轮被收掉的联网工具，可写的子 Agent 也拿不到（`SubAgentPermissionCeilingTest`）

## 核对后不需要改的

- Snip 非法 / 过期 ID、Micro-Compact 阈值前后、Collapse 只追加、摘要失败不替换视图：`FiveLayerContextTest`、`SummaryBreakerTest`、`ContextCollapseReplayTest` 已覆盖
- 静态规则：用户级、项目级、私用（`HAO.local.md`）、子目录、`.haocli/rules/` 按路径触发都已有，只缺组织统一下发的规则，没有需求不加。优先级、导入不越界、路径范围、符号链接已有测试
- 不做：平级队友互发消息、共享任务板、继承父对话的 Fork、子 Agent 再派子 Agent

## 记忆读取（对照完成，没改读取路径）

结果见 [2026-12-21 记忆读取对照](../../evals/results/2026-12-21-memory-recall-offline/README.md)。离线基线加一次真实模型对照（magpie，28 次调用）：B 没解决漏召回；C 补上了同义改写，但误注入比现有做法还高，每次提问多约 1.7 秒。按计划标准两者都不接入。做了两处不需要模型的小修：分数相同时新条目在前；记忆块注明不能放宽确认和权限。

## 决定（2026-12-21，用户要求按推荐方式处理）

1. 整批上限保持默认关闭：没有真实模型下的数据，不改默认值
2. 记忆 B/C：做了一次小规模真实对照，结论是不接入
3. 记忆小修：做了排序和提示语两处；“只命中泛词不注入”不做（会对着测试集调参）
4. 自动抽取事实保持默认开启：只取用户原话、逐字引用、过滤敏感信息、带来源标记，满足计划的硬条件

## Codex 独立验收（2026-12-21，Mac 上直接调用 `codex exec`，不经 Orca）

第一轮（候选 `55b5973`）：代码审查 4 项全部通过（默认不生效、锁内重读且不跨审批持锁、代理对、记忆只改排序）。指出的问题都已修：
- 整批落盘时某条摘要不比原文小会退出整个循环 → 改为跳过这条、继续处理下一条（`ToolResultBatchOffloadTest.aResultWhoseSummaryIsNotSmallerIsSkippedAndTheRestAreStillOffloaded`）
- `.env.example` 写的开关放进 `.env` 不生效（落盘设置只读系统属性和环境变量，这是原有问题）→ 读取顺序补上 `.env`
- 文档里“往前退一位”“直到回到上限以内”“24 小时后固定为 0.5”三处说法不准 → 改为和代码一致（时间加权实际 12 小时就降到 0.5）
- 测试在 Codex 沙箱里没跑起来（Maven 写不了 `~/.m2` 的锁文件），第二轮给沙箱加了 `~/.m2` 的写权限

第二轮（候选 `db3b4a2`，沙箱开放 `~/.m2`）：新测试 20 个、安全策略测试 85 个在沙箱里通过；quick 全量在沙箱里因绑定端口、审计目录、域名解析受限失败，属于环境限制（沙箱外全过）。上一轮问题确认已修。又指出的问题已修：
- 摘要不变小的条目已先写盘、留下没被引用的文件 → 先按同样格式估算摘要大小，不变小就不写盘
- 文件锁表只增不减 → 记录每个路径的使用者数，最后一个用完就移除
- `edit_file` 第一次读文件在锁外，可能读到并行写入中被截空的文件 → 第一次读也在锁里
- 文档：带 `offset`/`limit` 的读取在整批上限下仍可能落盘；源码注释“直到回到上限以内”改为“尽量”

第三轮（候选 `06be0f1`）：测试全过，11 项复核通过。剩余 4 项按用户要求修复：
- `edit_file` 第一次读等锁时被中断 → 恢复中断标志，按取消返回，不改文件
- 并行落盘时文件编号多一位导致实际摘要没变小 → 删掉刚写的文件，保持原文
- `.env.example` 错字“超时”改为“超限”
- 读回落盘文件的判断改为按解析后的路径，项目内绝对路径也认得

第四轮（候选 `eca549a`）：测试 113 个全过，上一轮 4 项确认修好。又指出写锁的取消处理问题，已修：
- 等锁期间取消（只设标记、不中断线程），拿到锁后仍会写 → 拿到锁后再看一次取消标记
- 等锁时被中断会记成“结果未知”、留下待核实记录 → 按“已取消”返回，不留记录
- 上一轮的中断测试在工具入口就返回了，没走到等锁分支 → 改为另一个线程先拿住锁，覆盖 edit_file、write_file 被中断和被取消三种情况

## 验证

- `mvn clean test -Pquick`（JDK 21）：改动前 2068 个全过；改动后 2087 个，0 失败（多出 19 个是新测试，其中真实调用那 1 个默认跳过），失败名单前后都为空
- quick 之外：`ToolRegistryTest`、`PathGuardTest`、`CommandGuardTest`、`AuditLogTest`、`ToolMetadataTest` 全过
- 修复前代码副本上，`ConcurrentFileEditTest` 和表情符号预览测试都失败，确认测试能抓到原缺陷
- 记忆真实模型对照：`-Dhaocli.memory.recall.live=true` 才运行，走 magpie，28 次调用（上限 40）
- 没跑：JDK 17（本机没有，靠 CI）、`haocli-eval` 编译（要先 `mvn install` 改本机仓库里的 jar，没做）
- 新测试：`ToolResultBatchOffloadTest`（7）、`ConcurrentFileEditTest`（2）、`ContextBatchOverloadTest`（1）、`SubAgentPermissionCeilingTest`（2）、`MemoryRecallOfflineEvalTest`（4 个离线 + 1 个默认跳过的真实调用）、`MemoryRetrievalOrderTest`（2）
