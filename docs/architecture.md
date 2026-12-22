# FlowCraft 系统架构与核心设计

本文档记录 **FlowCraft** 截至 **M3（DAG 核心引擎、异步执行、SSE 实时推流、重试容错、断点续跑与安全加固）** 的真实实现架构、核心算法取舍与数据模型设计，并标明后续阶段（M4～M5）的演进预留点。

---

## 一、总体分层架构

```mermaid
flowchart TB
    subgraph FE["Vue 3 + TypeScript 前端工作台"]
        FlowUI["Vue Flow 画布 (T/F 分支端口 & 实时状态脉冲)"]
        Inspector["节点属性检查器 (JSON 对象校验 & 未保存提醒)"]
        Drawer["执行快照、实时推流与一键断点续跑抽屉"]
    end

    subgraph API["Spring Boot 3.5 接口与安全层"]
        Sec["Spring Security + 无状态 HS256 JWT + SseTicketService"]
        Guard["SecuritySecretGuard (非 dev 默认密钥拦截)"]
        AuthAPI["AuthController (/api/v1/auth/**)"]
        WfAPI["WorkflowDraftController (/api/v1/workflows/**)"]
        RunAPI["WorkflowRunEndpoint (/validate, /dry-run, /resume, /stream-ticket, /stream)"]
    end

    subgraph Exec["执行编排与实时推送层 (module/execution/)"]
        ExecSvc["WorkflowExecutionService (异步提交、单用户并发限流、指纹断点续跑、敏感脱敏)"]
        EventBus["RedisExecutionEventBus (flowcraft:exec:event:* 单模式订阅 + 本地降级)"]
        SseSvc["ExecutionSseService (先订阅后查库、首包 SNAPSHOT、15s 心跳)"]
    end

    subgraph Engine["FlowCraft DAG 引擎 (engine/)"]
        Parser["DagParser (Kahn 拓扑排序 & 环检测)"]
        Resolver["TemplateResolver ({{node.data}} 递归插值)"]
        Sandbox["SafeExpressionEvaluator (SpEL AST 白名单沙箱)"]
        Registry["NodeExecutorRegistry (策略模式 SPI + UrlSecurityGuard 防 SSRF)"]
        Scheduler["DagScheduler (共享虚拟线程池 + 节点超时/指数退避 + 总超时预算)"]
    end

    subgraph Data["持久层与基础设施"]
        MySQL["MySQL 8.4 (Flyway V1 + V2 迁移)"]
        Redis["Redis 7.4 (Pub/Sub 事件广播 + 一次性 SSE Ticket)"]
    end

    FE --> Sec
    Sec --> AuthAPI
    Sec --> WfAPI
    Sec --> RunAPI
    RunAPI --> ExecSvc
    RunAPI --> SseSvc
    ExecSvc --> Parser
    ExecSvc --> Scheduler
    ExecSvc --> EventBus
    EventBus <--> Redis
    EventBus --> SseSvc
    Scheduler --> Resolver
    Scheduler --> Registry
    Registry --> Sandbox
    AuthAPI --> MySQL
    WfAPI --> MySQL
    ExecSvc --> MySQL
    Sec --> Redis
```

---

## 二、核心工程设计取舍

### 1. 编译态与定义态分离：`GraphDefinition` → `CompiledDag`
- **原始定义**（`GraphDefinition` / `NodeDef` / `EdgeDef`）：与前端 Vue Flow 序列化的 JSON 一一对应，全部使用 Java 21 `record` 保证不可变。
- **编译产物**（`CompiledDag`）：在 `DagParser.compile()` 阶段完成合法性校验（非空节点、ID 唯一、无悬空边、无自环、无重复边）与 **Kahn 算法环检测**，并预建：
  - `nodesById`：节点 O(1) 查表
  - `outgoingEdges` / `incomingEdges`：邻接表
  - `initialInDegree`：初始入度表
  - `topologicalOrder` & `entryNodeIds`：拓扑序与入口节点
- 环检测失败时，Kahn 算法直接定位剩余入度大于 0 的节点集合并随 `WORKFLOW_INVALID_GRAPH (42201)` 返回，方便前端精准提示。

### 2. 入度并发调度与「条件汇聚 Join 死锁」解法
工作流引擎中典型的难题是 **条件分支汇聚场景**：

```mermaid
flowchart LR
    T["trigger"] --> IF["CONDITION_IF"]
    IF -- "true" --> A["分支 A"]
    IF -- "false" --> B["分支 B"]
    A --> J["汇聚 Join 节点"]
    B --> J
```

如果只按“上游完成就减入度”处理，未命中的分支 `B` 不会执行，导致 `J` 的入度永远卡在 `1` 而死锁；如果简单跳过 `B` 却不区分“激活入边”与“跳过入边”，又可能误执行整条未命中链路。

**FlowCraft 的双计数器解法**（见 `DagScheduler`）：
- 为每个节点维护两个计数器：
  - `remainingIncoming`：尚未结算的入边数（初始等于 `initialInDegree`）
  - `activeIncoming`：实际被激活的入边数（初始为 `0`）
- 任一前置节点结算时，对其所有出边分别判定 `activated`（普通节点全为 `true`，`CONDITION_IF` 仅匹配 `selectedHandle` 的出边为 `true`）：
  - 无论 `activated` 真假，目标节点都执行 `remainingIncoming--`；
  - 仅当 `activated == true` 时，执行 `activeIncoming++`。
- 当目标节点 `remainingIncoming == 0`：
  - 若 `activeIncoming > 0` → 至少有一条有效路径抵达，立即派发到 Java 21 虚拟线程并发执行；
  - 若 `activeIncoming == 0` → 所有上游路径均被跳过，节点自身标记 `SKIPPED`，并以迭代队列向出边继续传播 `activated = false`（防止深层链路递归爆栈）。

### 3. Java 21 共享虚拟线程池、节点重试与双层超时预算
- `DagScheduler` 使用受 Spring 生命周期管理的共享 `Executors.newVirtualThreadPerTaskExecutor()`（`@PreDestroy` 统一关闭），避免单次执行 `try-with-resources close()` 被忽略中断的慢任务挂死。
- **节点级容错（`RetryPolicy`）**：支持 `nodeTimeoutMs`（默认 `30s`）、`maxRetries`（`0 ~ 5`）和指数退避 `retryBackoffMs * 2^(attempt-1)`（封顶 `60s`）；业务校验类异常（`BusinessException`）直接失败不重试。
- **工作流总超时与兄弟节点取消**：调度器支持整体超时预算（`flowcraft.execution.overall-timeout-ms`，默认 `300s`）。任一分支失败或整体超时后，先在锁内原子提交 `failed` 状态，再主动 `cancel(true)` 全部在途兄弟节点，将未启动下游统一标记 `SKIPPED`（杜绝残留 `PENDING`），并通过 `terminated` 标记阻断滞后线程的脏回调。
- **监听器异常隔离**：所有 `ExecutionEventListener` 回调都在图状态锁之外执行并包裹在 `safeNotify` 中，避免临时 DB 抖动影响 DAG 状态机正确性。

### 4. 节点快照预建行、敏感脱敏与配置指纹断点续跑
- **预建行 + `LambdaUpdateWrapper` 显式更新**：执行开始前先按 `topologicalOrder` 预先插入所有 `wf_node_execution` 行（`PENDING`）并记录每个节点的 SHA-256 指纹 `config_hash`（覆盖节点类型 + 键排序后的配置 JSON + 排序后的入边拓扑）。节点重试成功后通过 `LambdaUpdateWrapper` 显式将 `error_message` 写回 `NULL`，避免重试脏报错残留。
- **入参脱敏（`SensitiveDataMasker`）**：写入 `input_json` 前自动对 `Authorization`、`Cookie`、`X-Api-Key`、密码/Token 类字段进行掩码脱敏。
- **断点续跑级联失效算法**：`POST /api/v1/executions/{id}/resume` 基于失败父执行创建一条 `trigger_type = RESUME` 的新执行（不覆盖历史审计记录）。系统先汇总全部失效种子：
  1. 显式传入的 `forceRerunNodeIds`；
  2. 传入 `overrideTriggerPayload` 时的全部触发节点（防止 `{{trigger.*}}` 与 `{{trigger_1.*}}` 状态撕裂）；
  3. 在父执行中不存在、非 `SUCCESS`、节点类型变化，或 `config_hash` 变化的节点。
  随后沿 DAG 出边做 BFS 级联扩散，仅对未失效的 `SUCCESS` 节点复用 `output_json` 与 `selected_handle`（精准还原 `CONDITION_IF` 路由分支）。

### 5. 异步执行、Redis Pub/Sub 与无首包竞态的 SSE 实时推流
- **异步提交与单用户并发配额**：`dry-run?async=true` 与 `resume?async=true` 同步落库初始记录后立即返回 `RUNNING` 状态详情，避免长耗时节点触发前端 HTTP 超时；通过 `ConcurrentHashMap.compute` 原子限制单用户并发运行数（默认 `5`，超限返回 `42900`）。
- **Redis Pub/Sub 单模式订阅**：`RedisExecutionEventBus` 在每台实例仅维护一条 `PatternTopic("flowcraft:exec:event:*")` 订阅，收到消息后按 `executionId` 路由到本地订阅者，避免为每个 SSE 客户端频繁 `SUBSCRIBE/UNSUBSCRIBE`；若 Redis 暂时不可用则自动降级本地直发。
- **防首包竞态（Subscribe-Before-Snapshot）**：`ExecutionSseService.openStream()` 严格按以下顺序建立流：
  1. 先校验 `ownerId` 归属；
  2. 先注册事件订阅并开启有界预快照缓冲（最多 256 条）；
  3. 再查询数据库最新快照并发送首包 `event: SNAPSHOT`；
  4. 若快照已为终态（`SUCCESS / FAILED / CANCELED`）则立即关闭连接；否则按序回放缓冲并持续转发实时事件，同时开启 15s 心跳注释（`: heartbeat`），在 `EXECUTION_FINISHED`、断连或超时后自动清理订阅与定时器。

### 6. 纵深防御安全设计
- **无状态鉴权与一次性 SSE Ticket**：常规接口仅接受 `Authorization: Bearer <jwt>`；浏览器 `EventSource` 先经带 JWT 的 `POST /executions/{id}/stream-ticket` 换取 30s 有效、绑定 `executionId` 的一次性票据（Redis `SET EX` + 原子 `GETDEL`，支持本地降级），再以 `?ticket=` 建立 SSE 连接，长效 JWT 永不进入 URL 或代理日志。
- **非开发环境默认密钥拦截**：`SecuritySecretGuard` 在非 `dev/local/test` profile 启动时校验 `JWT_SECRET` 与 `CREDENTIAL_AES_KEY`，拒绝携带内置开发默认密钥启动。
- **SpEL AST 白名单沙箱**：`SafeExpressionEvaluator` 在解析后递归校验 `SpelNode` AST，仅放行属性/下标访问、字面量、比较/逻辑/基础算术与三元运算，彻底阻断 `T(...)`、`new`、`@bean`、任意方法调用、正则 `matches`（防 ReDoS）与集合投影/幂运算。
- **HTTP 节点防 SSRF 与流式限长**：`UrlSecurityGuard` 解析目标域名全部 A/AAAA 记录并拦截回环、RFC1918 私网、链路本地/云元数据（`169.254.169.254`）、CGNAT（`100.64.0.0/10`）、IPv6 ULA 及 IPv4-mapped 地址；`HttpRequestExecutor` 禁用自动重定向并手工跟踪（≤3 跳，每跳重检 DNS、跨源自动剥离 `Authorization`/`Cookie` 等敏感头），同时对响应体实施流式 1MB 硬上限保护。
- **密钥托管准备**：内置 `AesGcmCryptoUtil`（AES-256-GCM 随机 12 字节 IV + 128-bit 认证标签），供 M4 加密凭证库使用。

---

## 三、数据模型总览（Flyway `V1` + `V2`）

| 表名 | 职责 | 关键设计点 | 当前状态 |
| :--- | :--- | :--- | :--- |
| `sys_user` | 用户与角色 | `username` 唯一索引，BCrypt 密码哈希 | M1 已启用 |
| `wf_workflow` | 工作流主表 | 存可编辑 `draft_graph_json`（≤512KB）、`webhook_token`、Cron 配置 | M1 已启用 |
| `wf_workflow_version` | 不可变发布版本 | `(workflow_id, version_no)` 唯一索引，改草稿不污染线上实例 | M4 启用 |
| `wf_execution` | 执行实例主表 | `trigger_type`、`parent_execution_id`、V2 新增执行时图快照 `graph_json` | M2/M3 已启用 |
| `wf_node_execution` | 节点执行快照 | `(execution_id, node_id)` 唯一索引，V2 新增 `config_hash` 与 `selected_handle` | M2/M3 已启用 |
| `wf_credential` | 加密凭证库 | AES-256-GCM 密文 + 前端脱敏预览 | M4 启用 |
| `wf_template` | 内置演示模板 | 预置 3 套可一键导入展示流 | M5 启用 |

---

## 四、后续演进规划（M4～M5）

- **M4（自动化与 AI）**：落地 `wf_credential` 加密凭证管理、不可变版本发布（`wf_workflow_version`），基于 `NodeExecutor` SPI 扩展 `LLM_CHAT` / `NOTIFY` / `DELAY` 节点，接入动态 Cron 调度（Redis 分布式防重锁）与 Webhook 网关（Redis 幂等 + Lua 令牌桶限流）。
- **M5（模板、观测与工程化）**：落地内置演示模板、ECharts 运行统计看板、Testcontainers 集成测试与 GitHub Actions CI。
