# 节点协议、模板插值与表达式规范

本文档定义 FlowCraft 的画布图 JSON 协议、节点配置与输出结构、通用重试超时配置、`{{...}}` 变量插值语法，以及 `CONDITION_IF` 节点的 SpEL AST 白名单沙箱安全边界。

---

## 一、画布 JSON 协议（`GraphDefinition`）

工作流草稿（`draftGraphJson`，单图上限 512KB）与发布版本（`graphJson`）统一采用以下结构：

```json
{
  "nodes": [
    {
      "id": "trigger_1",
      "type": "MANUAL_TRIGGER",
      "label": "手动触发",
      "position": { "x": 100, "y": 180 },
      "config": {}
    },
    {
      "id": "http_1",
      "type": "HTTP_REQUEST",
      "label": "探测接口",
      "position": { "x": 360, "y": 180 },
      "config": {
        "method": "GET",
        "url": "https://httpbin.org/anything/{{trigger.service}}",
        "timeoutMs": 5000,
        "maxRetries": 2,
        "retryBackoffMs": 500,
        "nodeTimeoutMs": 10000,
        "failOnHttpError": false
      }
    },
    {
      "id": "if_1",
      "type": "CONDITION_IF",
      "label": "状态码校验",
      "position": { "x": 640, "y": 180 },
      "config": {
        "expression": "http_1.status == 200 && trigger.score >= 60"
      }
    }
  ],
  "edges": [
    { "id": "e1", "source": "trigger_1", "target": "http_1" },
    { "id": "e2", "source": "http_1", "target": "if_1" },
    { "id": "e3", "source": "if_1", "target": "next_ok", "sourceHandle": "true", "label": "true" },
    { "id": "e4", "source": "if_1", "target": "next_err", "sourceHandle": "false", "label": "false" }
  ]
}
```

> **分支连线规则**：`CONDITION_IF` 出边通过 `sourceHandle`（`"true"` / `"false"`，大小写不敏感）决定路由；前端画布已为 `CONDITION_IF` 渲染独立的绿色 `T` 和红色 `F` 出口句柄。

---

## 二、节点通用容错配置（M3 `RetryPolicy`）

所有非复用节点均可在 `config` 中配置以下容错参数（超出范围将自动钳制）：

| 字段 | 类型 | 默认值 | 合法范围 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `maxRetries` | `number` | `0` | `0 ~ 5` | 失败后的最大重试次数（总尝试次数 = `1 + maxRetries`）；`BusinessException` 不重试 |
| `retryBackoffMs` | `number` | `500` | `0 ~ 30000` | 首次退避基数，采用指数退避 `base * 2^(attempt-1)`，单次等待封顶 `60000ms` |
| `nodeTimeoutMs` | `number` | `30000` | `500 ~ 300000` | 节点单次尝试超时上限，超时后取消当前尝试并按重试策略决定是否重试 |

> 工作流级总超时预算由后端配置项 `flowcraft.execution.overall-timeout-ms` 统一兜底（默认 `300000ms`）。

---

## 三、已实现节点详细规范（M2～M3）

### 1. `MANUAL_TRIGGER`（手动触发）
- **配置项 (`config`)**：
  - `defaultPayload`（可选 `Object`）：当本次运行未传 `triggerPayload` 时作为默认输出，同时自动回填至运行上下文 `{{trigger.*}}`。
- **输出结构 (`output`)**：透传本次触发参数（或 `defaultPayload`），并自动补充 `triggeredAt`（ISO-8601 UTC 时间戳）。
- **下游引用方式**：既可通过 `{{trigger.xxx}}`，也可通过 `{{<节点ID>.xxx}}` 引用。

### 2. `HTTP_REQUEST`（HTTP 请求）
- **配置项 (`config`)**：
  | 字段 | 类型 | 必填 | 默认值 | 说明 |
  | :--- | :--- | :--- | :--- | :--- |
  | `url` | `string` | 是 | - | 仅允许 `http://` 或 `https://`，支持模板插值 |
  | `method` | `string` | 否 | `GET` | 支持 `GET / POST / PUT / DELETE / PATCH / HEAD` |
  | `headers` | `object` | 否 | `{}` | 自定义请求头，值支持模板插值；落库快照时自动对敏感头脱敏 |
  | `body` | `string \| object \| array` | 否 | `null` | 对象/数组自动 JSON 序列化并补 `Content-Type: application/json` |
  | `timeoutMs` | `number` | 否 | `10000` | HTTP 客户端单次网络超时，钳制在 `500 ~ 60000` ms |
  | `failOnHttpError` | `boolean` | 否 | `false` | `false` 时 4xx/5xx 正常返回供下游 IF 判断；`true` 时抛异常触发重试或中断 |
- **安全与资源边界**：
  - **防 SSRF（`UrlSecurityGuard`）**：默认（`flowcraft.http.allow-private-network=false`）解析目标主机全部 IP 并阻断回环（`127.0.0.0/8`、`::1`）、私网（`10/8`、`172.16/12`、`192.168/16`）、链路本地与云元数据（`169.254.169.254`）、CGNAT（`100.64.0.0/10`）、IPv6 ULA（`fc00::/7`）与 IPv4-mapped IPv6 地址。
  - **安全重定向**：禁用底层自动跳转，手工处理最多 `3` 跳重定向；每跳重新做 SSRF 校验，且跨源跳转自动剥离 `Authorization`、`Cookie`、`Proxy-Authorization`、`X-Api-Key`。
  - **响应体限长**：按流式读取强制上限 `1MB`（`flowcraft.http.max-response-bytes`），防止大响应导致 OOM。
- **输出结构 (`output`)**：
  ```json
  {
    "status": 200,
    "ok": true,
    "headers": { "content-type": "application/json" },
    "body": { "repo": "flowcraft", "stars": 520 },
    "rawBody": "{\"repo\":\"flowcraft\",\"stars\":520}",
    "durationMs": 42
  }
  ```
  > 若响应体是合法 JSON 对象或数组，`body` 会自动反序列化为结构化对象，方便下游直接写 `{{http_1.body.stars}}`。

### 3. `CONDITION_IF`（条件分支）
- **配置项 (`config`)**：
  - `expression`（必填 `string`）：只读 SpEL 布尔表达式，例如 `http_1.status == 200 && trigger.amount >= 100`；在 `validate` 与启动阶段即通过 AST 白名单语法预校验。
- **输出结构 (`output`)**：
  ```json
  {
    "expression": "http_1.status == 200",
    "matched": true,
    "branch": "true"
  }
  ```
- **路由句柄 (`selectedHandle`)**：`"true"` 或 `"false"`（持久化至 `wf_node_execution.selected_handle`，供断点续跑精确还原）。

### 规划中节点（M4 接入，前端组件库已标注「M4 开发中」）
- `CRON_TRIGGER`：动态 Cron 定时触发器（配合 Redis 分布式防重锁）
- `WEBHOOK_TRIGGER`：外部 HTTP 回调触发器（配合 Redis 幂等与 Lua 限流）
- `DELAY`：可控延时等待节点
- `LLM_CHAT`：兼容 OpenAI 协议的大模型对话节点（关联 `wf_credential`）
- `NOTIFY`：飞书 / 钉钉 / 企业微信 Webhook 与邮件通知节点

---

## 四、模板变量插值规则（`TemplateResolver`）

除 `CONDITION_IF`（直接将原始表达式交给沙箱）外，所有节点的 `config` 在执行前都会经过 `TemplateResolver.resolveMap()` 递归解析：

1. **路径语法**：
   - 点路径：`{{trigger.body.repo}}`、`{{http_1.status}}`
   - 数组/列表索引：`{{http_1.body.items[0].title}}` 或 `{{http_1.body.items.0.title}}`
2. **精确占位符类型保留**：
   - 当字段值**完全等于**一个占位符（如 `"count": "{{http_1.body.stars}}"`），保留原始 Java 类型（如 `Integer 520` / `Boolean` / `Map` / `List`），不强转字符串。
   - 当字段包含混合文本（如 `"title": "Stars: {{http_1.body.stars}}"`），执行字符串拼接；缺失路径安全替换为空串 `""`，不抛 NPE。

---

## 五、SpEL AST 白名单沙箱安全边界（`SafeExpressionEvaluator`）

`CONDITION_IF` 在求值前会解析出 `SpelNode` 语法树并进行**严格 AST 节点白名单校验**，求值时仅使用 `SimpleEvaluationContext` + 只读 `ReadOnlyMapAccessor`（零方法解析器）：

- **允许的 AST 节点**：
  - 复合路径、属性访问与 Map/List 索引：`http_1.body.items[1].price`
  - 比较与逻辑运算：`==`, `!=`, `>`, `>=`, `<`, `<=`, `&&`, `||`, `!`
  - 基础算术与三元/Elvis 运算：`+`, `-`, `*`, `/`, `%`, `?:`
  - 字面量（字符串、数字、布尔、`null`）与括号分组
- **明确阻断的语法（抛出 `42201 WORKFLOW_INVALID_GRAPH`）**：
  - 类型引用与构造器：`T(java.lang.Runtime)...`、`new java.lang.ProcessBuilder(...)`
  - Spring Bean 与变量引用：`@workflowService...`、`#root`
  - 反射与任意方法调用：`trigger.getClass()`、`str.substring(0, 3)`
  - 正则 `matches` 运算（防灾难性回溯 ReDoS）、幂运算 `^`、内联集合/投影选择（`{...}`、`.?[...]`、`.![...]`）
  - 超过 512 字符的超长表达式

---

## 六、如何扩展一个新节点（SPI 指南）

只需在 `com.flowcraft.engine.executor` 下新增一个实现 `NodeExecutor` 接口的 Spring `@Component`：

```java
@Component
public class DelayNodeExecutor implements NodeExecutor {

    @Override
    public NodeType supportedType() {
        return NodeType.DELAY;
    }

    @Override
    public NodeExecutionResult execute(NodeExecutionContext ctx) throws Exception {
        long ms = ((Number) ctx.resolvedConfig().getOrDefault("delayMs", 1000)).longValue();
        Thread.sleep(Math.min(Math.max(ms, 0), 30_000));
        return NodeExecutionResult.of(Map.of("sleptMs", ms));
    }
}
```

`NodeExecutorRegistry` 会在启动时自动扫描并注册该实现，无需修改 `DagScheduler` 或控制器代码。
