# FlowCraft REST & SSE API 文档（M1～M3）

Base URL（本地默认）：`http://localhost:8080/api/v1`

---

## 一、通用约定

### 1. 认证方式
除 `/health`、`/auth/register`、`/auth/login` 与后续 `/webhooks/**` 外，所有接口均需通过请求头携带无状态 JWT：

```http
Authorization: Bearer <accessToken>
```

对于浏览器原生 `EventSource`（无法自定义请求头）访问的 SSE 推流端点 `GET /executions/{executionId}/stream`，需先通过带 `Authorization` 头的 `POST /executions/{executionId}/stream-ticket` 换取 30 秒有效、绑定执行 ID 的一次性票据，再以 `?ticket=<ticket>` 建立连接（长效 JWT 不允许出现在 URL 参数中）。

### 2. 统一响应体（`ApiResponse<T>`）
```json
{
  "code": 0,
  "message": "OK",
  "data": {},
  "timestamp": 1766030000000
}
```

### 3. 业务错误码（`ErrorCode`）
| 业务码 `code` | HTTP 状态码 | 含义 |
| :--- | :--- | :--- |
| `0` | `200` | 成功 |
| `40000` | `400` | 参数校验失败（含非法状态续跑、超长草稿 JSON） |
| `40100` | `401` | 未登录、JWT 失效或 SSE Ticket 无效/已消费 |
| `40101` | `401` | 用户名或密码错误 |
| `40300` | `403` | 无权访问他人资源或账号已禁用 |
| `40400` | `404` | 资源不存在 |
| `40900` | `409` | 资源冲突（如用户名已存在） |
| `42201` | `422` | 工作流 DAG 非法（环路、悬空边、非法表达式或配置） |
| `42900` | `429` | 触发限流（单用户并发运行数超限，默认上限 5；M4 复用至 Webhook 限流） |
| `50000` | `500` | 服务端内部错误 |

---

## 二、健康检查与认证接口

### `GET /health`
检查后端服务存活状态（无需鉴权）。

### `POST /auth/register`
注册账号并直接签发 JWT（重名返回 `40900`）。
```json
// Request
{
  "username": "alice",
  "password": "password123",
  "nickname": "Alice"
}
```

### `POST /auth/login`
用户名密码登录，返回 `accessToken`、`expiresIn` 与 `user` 信息。

### `GET /auth/me`
获取当前登录用户资料（需鉴权）。

---

## 三、工作流草稿管理接口

所有工作流接口严格按 `ownerId` 隔离，越权访问返回 `40300`。

### `GET /workflows`
按最近更新时间倒序返回当前用户的全部工作流摘要列表。

### `POST /workflows`
新建一条工作流草稿（不传 `draftGraphJson` 时自动初始化包含单个 `MANUAL_TRIGGER` 节点的默认画布）。
```json
// Request
{
  "name": "服务健康巡检流",
  "description": "探测接口并根据状态码分流"
}
```

### `GET /workflows/{workflowId}`
获取工作流完整详情（含 `draftGraphJson`、`webhookToken`、Cron 配置等）。

### `PUT /workflows/{workflowId}`
保存工作流名称、描述与画布 `draftGraphJson`（校验为合法 JSON 字符串且不超过 512KB）。

### `DELETE /workflows/{workflowId}`
删除工作流。

---

## 四、DAG 校验、试运行、断点续跑与快照查询接口

### `POST /workflows/{workflowId}/validate`
对当前草稿执行完整静态校验：JSON 结构、节点唯一性、悬空边/自环、Kahn 拓扑环检测、执行器存在性、节点配置与 `CONDITION_IF` SpEL AST 沙箱语法校验。
```json
// Response data
{
  "valid": true,
  "topologicalOrder": ["trigger_1", "http_1", "if_1", "ok_branch"],
  "entryNodeIds": ["trigger_1"],
  "nodeCount": 4,
  "edgeCount": 3
}
```

### `POST /workflows/{workflowId}/dry-run?async=false`
按当前草稿执行一次手动试运行。
- `async=false`（默认）：同步等待执行完成后返回终态 `ExecutionDetailDto`。
- `async=true`：同步落库初始 `RUNNING` 执行记录与 `PENDING` 节点快照后**立即返回**，由虚拟线程在后台调度执行，前端可立即衔接 SSE 实时推流。
```json
// Request（可选）
{
  "triggerPayload": {
    "score": 85,
    "service": "zhikeban-rag"
  }
}
```

### `POST /executions/{executionId}/resume?async=false`
基于指定 `FAILED` 执行记录发起**断点续跑**，创建一条 `triggerType = "RESUME"`、`parentExecutionId = {executionId}` 的新执行：
- 未受影响且配置指纹（节点类型 + 配置 + 入边拓扑）未变的上游 `SUCCESS` 节点直接复用输出与 `selectedHandle`（`reused = true`）；
- 失败节点、配置变更节点、以及显式指定的 `forceRerunNodeIds` 及其所有下游节点自动级联失效重跑；
- 传入 `overrideTriggerPayload` 时自动使所有触发节点及其下游失效重跑。
```json
// Request（均可选）
{
  "overrideTriggerPayload": null,
  "forceRerunNodeIds": ["http_1"]
}
```

### `GET /workflows/{workflowId}/executions?limit=20`
查询指定工作流最近的运行历史摘要（`limit` 范围 `1 ~ 50`，按 ID 倒序）。

### `GET /executions/{executionId}`
查询某次执行的完整详情与按拓扑序排列的 `nodes` 快照列表：
- 节点状态涵盖 `PENDING / RUNNING / RETRYING / SUCCESS / FAILED / SKIPPED`；
- 包含 `attemptCount`、`reused`、`selectedHandle`、`input`（敏感请求头已脱敏）、`output`、`errorMessage` 与 `durationMs`。

---

## 五、SSE 实时推流接口（M3）

### `POST /executions/{executionId}/stream-ticket`
校验执行归属后，签发一枚短时（默认 30s）、单次消费、绑定该 `executionId` 的 SSE 票据。
```json
// Response data
{
  "ticket": "8f3c...URLSafeBase64...",
  "expiresInSeconds": 30
}
```

### `GET /executions/{executionId}/stream?ticket=<ticket>`
建立 `Content-Type: text/event-stream` 长连接（也支持直接使用 `Authorization: Bearer <jwt>` 请求头，便于 `curl` 调试）。

推送事件规范：

| SSE `event` 名称 | `data` 结构 | 说明 |
| :--- | :--- | :--- |
| `SNAPSHOT` | `ExecutionDetailDto` | 连接建立后立即推送首包全量快照；若执行已是终态则随即正常关闭连接 |
| `EXECUTION_STARTED` | `ExecutionStreamEvent` | 执行已启动 |
| `NODE_STARTED` | `ExecutionStreamEvent` | 某节点进入 `RUNNING`（含 `attemptCount`） |
| `NODE_RETRYING` | `ExecutionStreamEvent` | 某节点尝试失败，进入退避等待（`RETRYING`） |
| `NODE_COMPLETED` | `ExecutionStreamEvent` | 节点执行成功（含 `reused`、`durationMs`） |
| `NODE_SKIPPED` | `ExecutionStreamEvent` | 节点因未命中分支或上游失败被跳过 |
| `NODE_FAILED` | `ExecutionStreamEvent` | 节点最终失败（含 `message`） |
| `EXECUTION_FINISHED` | `ExecutionStreamEvent` | 整条执行进入终态，推送后服务端自动关闭 SSE 连接 |

> 活跃连接每 15 秒发送一次标准 SSE 心跳注释 `: heartbeat` 保活；客户端断连或超时后服务端自动释放 Redis 事件订阅句柄。
