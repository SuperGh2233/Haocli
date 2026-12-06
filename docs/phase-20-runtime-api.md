# 第 20 期：异步后台任务 + Runtime API

> 当前状态：MVP 已落地。第 20 期补齐无头与后台执行入口；第 21 期 图片输入 已独立完成，不依赖本期 API。

## 已交付

### 后台任务

- `DurableTaskManager`：SQLite 持久化任务队列
- 默认数据库：`~/.haocli/tasks/tasks.db`
- 生命周期：
  - `enqueued`
  - `running`
  - `completed`
  - `failed`
  - `canceled`
- Worker Pool：默认 2 个后台 worker，可用 `HAOCLI_TASK_WORKERS` 或 `-Dhaocli.task.workers` 覆盖
- 进程重启后，只处理原执行进程已经退出、且项目和权限配置匹配的任务。有安全检查点的任务继续执行，最终回复已入库的任务直接发布结果。
- 一次工具批次可能有副作用且执行结果尚未入库时，任务停止并提示核实。旧版队列未记录项目配置和恢复位置，升级时保留任务并将未完任务标记为失败，方便核实后重新提交。
- 模型瞬时错误、纯只读任务的工具超时和进程退出后的自动恢复，共用同一任务的 3 次执行名额。两次重试依次等待 500 毫秒、1 秒。恢复时从当前预算中扣除已发起的模型请求、已记录的 Token 和从首次启动算起的耗时。
- CLI 命令：
  - `/task` 或 `/task list [N]`
  - `/task add <任务内容>`
  - `/task cancel <task_id>`
  - `/task log <task_id>`
- 执行日志显示最近 30 条分类记录和重试等待时间。上下文恢复使用最近一次保存的对话，图片本体省略，保留现有会话历史和文字引用。

### Runtime API

实现位于 `src/main/java/com/haocli/runtime/api/`，使用 JDK 内置 `HttpServer`，不引入 Spring / Javalin。

启动：

```bash
HAOCLI_RUNTIME_API_KEY=your_local_api_key \
java -jar target/haocli-1.0-SNAPSHOT.jar serve --http --port 8080
```

安全策略：

- 仅监听 `127.0.0.1`
- 必须配置 `HAOCLI_RUNTIME_API_KEY` 或 `-Dhaocli.runtime.api.key`
- 请求头支持：
  - `Authorization: Bearer <key>`
  - `X-Hao CLI-API-Key: <key>`

端点：

- `POST /v1/threads`：创建 thread
- `POST /v1/threads/{id}/turns`：提交一轮 Agent 输入，异步执行
- `GET /v1/threads/{id}/events`：以 SSE 格式回放事件

### 提交重试与重启恢复

- 客户端可在提交时带 `Idempotency-Key`，例如 `ticket-421-step-1`。键长 1–128 个字符，由字母、数字、点、下划线、冒号和短横线组成。
- 同一 thread 内，以相同的键和 `input` 重发时，服务端返回 `202`、原有轮次 ID 和当前状态。相同键搭配不同输入时返回 `409`。省略键时，每次提交独立执行。
- 新轮次、开始事件和初始检查点一起落盘。服务用相同项目路径、工具权限和沙箱配置启动时，会接管原执行进程已退出的轮次。
- 已保存 Agent 结束记录时直接补齐结尾。否则，从安全检查点在原轮次 ID 下续跑，跳过已确认成功的相同写操作。写入结果待核实或没有安全检查点时，生成 `turn.failed`，`reason` 为 `process_interrupted`。可回放事件核实后决定是否发起新轮次。
- 重启后最多接着执行两次，恢复时延续已用的模型请求、已记录的 Token 和首次提交后的耗时。服务运行期间的模型或工具失败会报告原因。
- 旧版事件仍可回放。旧轮次缺少执行检查点时，沿用保存结果或标记中断的处理方式。

### 事件格式

- `thread.created`
- `turn.started`
- `turn.resumed`，包含原有 `turn_id` 和本次 `attempt`
- `message.delta`
- `turn.completed`
- `turn.failed`
- `agent.<type>`（2026-11-26 起）：Agent 执行过程中的每个事件，`<type>` 和无界面模式 stream-json 的 `type` 一样（`turn_started`、`model_request_started`、`reasoning_delta`、`text_delta`、`tool_call_started`、`tool_call_finished`、`tool_call_skipped`、`notice`、`usage`、`turn_finished`），字段说明见 `docs/specs/headless-mode.md`

`agent.*` 事件的 `data` 是 `{"turn_id":"turn_…","event":{…}}`：`turn_id` 是 `POST /turns` 返回的 id，`event` 和 stream-json 的一行完全相同（`event` 里的 `turn_started` / `turn_finished` 还有 Agent 内部自己的 `turn_id`，两者不是一回事）。连续的思考 / 正文增量会先合并（最多 512 个字符一条）再写入，所以条数比 token 少。以后可能加新的事件类型，客户端遇到不认识的事件名直接跳过。

带检查点的轮次还在 `agent.*` 事件外层附上 `attempt`。同一个轮次可以有多次内部 Agent 执行。客户端仍以外层的 `turn.completed` 或 `turn.failed` 判断整个轮次是否结束。

结束事件按模型那一轮的执行状态发（2026-11-26 起，`docs/adr/ADR-0002-result-semantics.md`）：

| 执行状态 | 结束事件 |
|---|---|
| `completed` | `message.delta`（整段回答）+ `turn.completed`，`data` 带 `"agent_status":"completed"` |
| `partial`（到达上限或停滞后整理出的部分结果） | `message.delta` + `turn.completed`，带 `"agent_status":"partial"` |
| `failed` / `cancelled` | 只发 `turn.failed`，`error` 是失败原因，带 `agent_status`；不发 `message.delta` |

之前模型调用失败时也发 `message.delta`（内容是错误文本）和 `turn.completed`，只看外层事件的客户端会把失败当成功（第 12 轮测试报告发现）。客户端判断“这一轮结束了”要同时监听 `turn.completed` 和 `turn.failed`。

每个任务默认最多 50 次模型请求、200 万 Token、30 分钟，用环境变量 `HAOCLI_UNATTENDED_MAX_TURNS`、`HAOCLI_UNATTENDED_MAX_TOKENS`、`HAOCLI_UNATTENDED_TIMEOUT` 调整（细则见 `docs/specs/headless-mode.md` 的“上限”）。

所有事件的 `data` 都由 Jackson 生成，回答里有制表符等控制字符时也是合法 JSON（之前手写转义会写出不合法的 JSON）。

## 当前边界

- Runtime API MVP 是事件回放式 SSE，不做长连接持续阻塞推送
- 后台任务 runner 使用 headless ReAct Agent，不复用交互式 TUI 的 HITL 输入
- 后台任务取消通过线程中断 + 状态标记实现；正在进行的远端 LLM HTTP 调用能否立即停止取决于底层 client 边界
- Runtime API 当前不模拟完整 OpenAI Assistants API schema，只保留兼容方向的 threads / turns / events 主路径

## 验证

```bash
mvn test -Dtest=DurableTaskManagerTest,RuntimeApiServerTest,CliCommandParserTest
```

建议回归：

```bash
mvn test -Pquick
mvn test
mvn -q clean package -DskipTests
HAOCLI_RUNTIME_API_KEY=test java -jar target/haocli-1.0-SNAPSHOT.jar serve --http --port 0
```
