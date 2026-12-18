# FlowCraft REST API 文档（M1～M2）

Base URL（本地默认）：`http://localhost:8080/api/v1`

---

## 一、通用约定

### 1. 认证方式
除 `/health`、`/auth/register`、`/auth/login` 与后续 `/webhooks/**` 外，所有接口均需在请求头携带无状态 JWT：

```http
Authorization: Bearer <accessToken>
```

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
| `40000` | `400` | 参数校验失败 |
| `40100` | `401` | 未登录或 Token 失效 |
| `40101` | `401` | 用户名或密码错误 |
| `40300` | `403` | 无权访问他人资源或账号已禁用 |
| `40400` | `404` | 资源不存在 |
| `40900` | `409` | 资源冲突（如用户名已存在） |
| `42201` | `422` | 工作流 DAG 非法（环路、悬空边、非法表达式或配置） |
| `42900` | `429` | 触发限流（M4 启用） |
| `50000` | `500` | 服务端内部错误 |

---

## 二、健康检查与认证接口

### `GET /health`
检查后端服务存活状态（无需鉴权）。

### `POST /auth/register`
注册账号并直接签发 JWT。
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
保存工作流名称、描述与画布 `draftGraphJson`（校验为合法 JSON 字符串）。

### `DELETE /workflows/{workflowId}`
删除工作流。

---

## 四、DAG 校验、试运行与快照查询接口

### `POST /workflows/{workflowId}/validate`
对当前草稿执行完整静态校验：JSON 结构、节点唯一性、悬空边/自环、Kahn 拓扑环检测、执行器存在性及节点配置校验。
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

### `POST /workflows/{workflowId}/dry-run`
立即按当前草稿执行一次手动试运行，同步将执行实例与所有节点快照写入 MySQL 并返回完整详情。
```json
// Request（可选）
{
  "triggerPayload": {
    "score": 85,
    "service": "zhikeban-rag"
  }
}
```

### `GET /workflows/{workflowId}/executions?limit=20`
查询指定工作流最近的运行历史摘要（`limit` 范围 `1 ~ 50`，按 ID 倒序）。

### `GET /executions/{executionId}`
查询某次执行的完整详情与按拓扑序排列的 `nodes` 快照列表（`input`、`output` 已反序列化为 JSON 对象，`status` 包含 `SUCCESS / FAILED / SKIPPED / PENDING / RUNNING`）。
