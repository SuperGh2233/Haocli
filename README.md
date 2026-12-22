# Hao CLI

[![CI](https://github.com/SuperGh2233/Haocli/actions/workflows/ci.yml/badge.svg)](https://github.com/SuperGh2233/Haocli/actions/workflows/ci.yml) · [项目展示](https://supergh2233.github.io/Haocli/) · [工程文档](docs/index.md)

**用 Java 实现的终端编码 Agent。** 在项目目录里提出问题，Hao CLI 可以搜索代码、读取文件，也可以在获得相应权限后修改文件、运行命令。

开发这套工具时，我最关心三个问题。模型要求写文件时谁来决定放行？工具失败后，调用方怎么知道实际发生了什么？任务被取消后，下一次运行还能正常开始吗？下面的示例可以在本地重现这些行为。

> **个人项目已进入维护期。** 保留 CLI、Java 接口和实验代码，优先修复可复现的问题、补回归测试、校正使用说明。暂停扩展功能和大规模模型评测。[本地验收与复现](docs/evals/2026-12-22-closeout.md) · [历次迭代记录](ROADMAP.md)

## 不配密钥，先跑一个例子

建议使用 JDK 21 和 Maven，编译目标为 Java 17。以下命令适用于 macOS、Linux 和 Windows PowerShell。首次构建需要下载依赖。

```bash
git clone https://github.com/SuperGh2233/Haocli.git
cd Haocli
mvn test "-DskipTests=false" "-Dtest=HaoRuntimeExampleTest,HaoRuntimeCancellationTest"
```

这 8 个用例使用预设的模型回复和临时目录。可以从两个断言开始读。

- [只读模式下写文件](src/test/java/com/haocli/sdk/example/HaoRuntimeExampleTest.java) · 即使模型主动要求写入，工具仍返回 `DENIED`，目录里没有 `x.txt`。模型解释完原因后，本轮对话可以正常结束。业务端还要检查工具事件和实际产物。
- [嵌套调用后取消](src/test/java/com/haocli/agent/HaoRuntimeCancellationTest.java) · 同一实例忙时拒绝重入。另一个实例可以在回调内运行，返回后外层仍能收到取消请求。初始化失败后可复用原实例。

## 用自己的项目试一次

先构建可执行 JAR。默认打包跳过测试，回归请单独运行上面的命令。

```bash
mvn clean package
```

在当前目录配置 `DEEPSEEK_API_KEY`，也可以参考 [配置样例](.env.example) 使用其他模型。已有 `.env` 时直接编辑并保留原配置。首次创建可选用以下命令。

**macOS / Linux**

```bash
cp -n .env.example .env
```

**Windows PowerShell**

```powershell
if (!(Test-Path .env)) { Copy-Item .env.example .env }
```

填好密钥后运行。模型请求会发送任务和相关内容，可能产生费用。请使用允许分享的测试项目，别把密钥提交到 Git。

```bash
# 在仓库根目录执行一次只读任务，输出逐行 JSON 事件
java -jar target/haocli-1.0-SNAPSHOT.jar -p "找出取消任务的入口，给出文件名和方法名" --output-format stream-json

# 或进入交互终端
java -jar target/haocli-1.0-SNAPSHOT.jar
```

`-p` 默认只读，写文件需要 `--permission-mode edit`，执行命令需另行授权。交互模式有独立的权限设置。请在可信目录中运行，路径检查和命令确认无法提供完整的系统隔离。[无界面模式和退出码](docs/specs/headless-mode.md)

## 常用命令

| 命令 | 作用 |
| --- | --- |
| `/plan [任务]` | 用 Plan-and-Execute 执行（`Enter` 执行、`I` 补充要求、`ESC` 取消） |
| `/team [任务]` | 用 Multi-Agent 协作执行 |
| `/mode auto\|plan\|ask` | 切换确认档位（也可 `Shift+Tab`） |
| `/context` | 查看上下文各部分占用的 Token |
| `/compact` | 手动压缩对话 |
| `/save`、`/memory` | 保存和管理长期记忆 |
| `/init` | 为当前项目生成 `HAO.md` 项目规则 |
| `/resume`、`--continue` | 恢复之前的会话 |
| `/skill list`、`/skill show <名称>`、`/skill reload` | 列出、查看、重新加载技能 |
| `/mcp` | 管理 MCP server |
| `/permissions` | 查看和撤销已记住的权限规则 |

## 从任务到结果

| 阅读入口 | 关注点 |
| --- | --- |
| [运行时架构](docs/architecture/HAO-RUNTIME-ARCHITECTURE.md) | AgentLoop 组织模型请求和工具回传。普通问答、计划执行和多 Agent 协作共用执行逻辑。 |
| [Java 调用入口](src/main/java/com/haocli/agent/HaoRuntime.java) | 调用方可以注入模型、工具和上下文，订阅事件。嵌入时请显式设置运行预算，单实例一次执行一个任务。 |
| [结果语义](docs/adr/ADR-0002-result-semantics.md) | 将工具结果、执行结束原因和用户目标分开判断。 |
| [上下文管理](docs/architecture/CONTEXT-ENGINEERING.md) | 跟踪历史消息的裁剪、折叠和摘要，以及恢复会话时如何重建模型视图。 |

### 压缩上下文，能让任务完成得更好吗？

2026-12-20 用 12 道长会话续做题做了三组对照（DeepSeek V4.1 Flash，32K 上下文预算，每组每题一次，外部测试和隐藏用例验收）。保留历史和简单截断各过 11 题，五层策略只过 8 题：请求投影每次请求都会触发，只留最近 2 条工具结果，模型反复重读同一个文件，直到用完请求上限。简单截断用的 Token 最少，但缓存命中率只有 41%，实际扣费是保留历史的 2.14 倍。

请求投影已改为只增不减的稳定清理集合。2026-12-21 修复后三组重跑：五层策略通过 11/12，与简单截断持平，因为缓存命中率更高，每成功一题的点数少 32.7%；保留历史通过 10/12，仍然最省点数。每组每题只跑一次，只能说明方向。

把 12 题放进同一段会话，模拟 256K 上限。保留历史只过 3 题，其中最后 4 题因超限未能发送。普通截断和五层策略均过 11 题，每通过一题分别实扣 8.52 和 3.58 点。给简单截断换上接近上限再集中清理、后续沿用清理结果的规则，补充组也过了 11 题，实扣 6.80 点 / 题。补充组的实扣合计约为拟合单价估算的两倍。事后按相同单价重算，补充组与五层策略分别约 3.40 和 3.57 点 / 题。这次对照提示清理时机值得优先检查，尚不能证明五层都有额外收益。

[正式对照结果](docs/evals/results/2026-12-20-formal/README.md) · [修复后重跑](docs/evals/results/2026-12-21-rerun/README.md) · [长会话超窗口](docs/evals/results/2026-12-21-long-session/README.md) · [踩坑记录](docs/articles/haocli-context-collapse-pitfall.md) · [更早的 5 题小样本对照](docs/evals/results/2026-11-28-context-ablation.md) · [历史使用指南](docs/guide.md)

## 作者

Hao CLI 由 [SuperGh2233](https://github.com/SuperGh2233) 独立开发和维护。

## 许可证

仓库暂未包含许可证文件，使用前请联系作者确认授权范围。
