# FlowCraft 系统架构与核心设计

本文档记录 **FlowCraft** 截至 **M2（DAG 核心引擎 MVP 闭环）** 的真实实现架构、核心算法取舍与数据模型设计，并标明后续阶段（M3～M5）的演进预留点。

---

## 一、总体分层架构

```mermaid
flowchart TB
    subgraph FE["Vue 3 + TypeScript 前端工作台"]
        FlowUI["Vue Flow 画布 & 自定义节点 (T/F 分支端口)"]
        Inspector["节点属性检查器"]
        Drawer["执行快照与历史抽屉"]
    end

    subgraph API["Spring Boot 3.5 接口与安全层"]
        Sec["Spring Security + 无状态 HS256 JWT"]
        AuthAPI["AuthController (/api/v1/auth/**)"]
        WfAPI["WorkflowDraftController (/api/v1/workflows/**)"]
        RunAPI["WorkflowRunEndpoint (/validate, /dry-run, /executions)"]
    end

    subgraph Engine["FlowCraft DAG 引擎 (engine/)"]
        Parser["DagParser (Kahn 拓扑排序 & 环检测)"]
        Resolver["TemplateResolver ({{node.data}} 递归插值)"]
        Sandbox["SafeExpressionEvaluator (只读 SpEL 沙箱)"]
        Registry["NodeExecutorRegistry (策略模式 SPI 自动装配)"]
        Scheduler["DagScheduler (入度并发调度 + 分支跳过传播)"]
    end

    subgraph Data["持久层与基础设施"]
        MySQL["MySQL 8.4 (Flyway 7 张核心表)"]
        Redis["Redis 7.4 (M3/M4 接入 SSE PubSub、锁、限流)"]
    end

    FE --> Sec
    Sec --> AuthAPI
    Sec --> WfAPI
    Sec --> RunAPI
    RunAPI --> Parser
    RunAPI --> Scheduler
    Scheduler --> Resolver
    Scheduler --> Registry
    Registry --> Sandbox
    AuthAPI --> MySQL
    WfAPI --> MySQL
    RunAPI --> MySQL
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
- 环检测失败时，Kahn 算法可以直接定位出剩余入度大于 0 的节点集合并随 `WORKFLOW_INVALID_GRAPH (42201)` 返回，方便前端精准提示。

### 2. 入度并发调度与「条件汇聚 Join 死锁」解法
工作流引擎里最容易踩坑的是 **条件分支汇聚场景**：

```mermaid
flowchart LR
    T["trigger"] --> IF["CONDITION_IF"]
    IF -- "true" --> A["分支 A"]
    IF -- "false" --> B["分支 B"]
    A --> J["汇聚 Join 节点"]
    B --> J
```

如果只按“上游完成就减入度”处理，未命中的分支 `B` 不会执行，导致 `J` 的入度永远从 `2` 卡在 `1` 而死锁；如果简单把 `B` 跳过但不区分“激活入边”与“跳过入边”，又可能误执行整条未命中链路上的节点。

**FlowCraft 的双计数器解法**（见 `DagScheduler`）：
- 为每个节点维护两个计数器：
  - `remainingIncoming`：尚未结算的入边数（初始等于 `initialInDegree`）
  - `activeIncoming`：实际被激活的入边数（初始为 `0`）
- 任一前置节点结算时，对其所有出边分别判定 `activated`（普通节点全为 `true`，`CONDITION_IF` 仅匹配 `selectedHandle` 的出边为 `true`）：
  - 无论 `activated` 真假，目标节点都执行 `remainingIncoming--`；
  - 仅当 `activated == true` 时，执行 `activeIncoming++`。
- 当目标节点 `remainingIncoming == 0`：
  - 若 `activeIncoming > 0` → 至少有一条有效路径抵达，立即派发到 Java 21 虚拟线程并发执行；
  - 若 `activeIncoming == 0` → 所有上游路径均被跳过，节点自身标记 `SKIPPED`，并以迭代队列向其出边继续传播 `activated = false`（防止深层链路递归爆栈）。

### 3. Java 21 虚拟线程与生命周期钩子解耦
- `DagScheduler` 使用 `Executors.newVirtualThreadPerTaskExecutor()` 配合 `CompletableFuture` 调度所有无依赖关系的同层节点，在 HTTP / LLM 等 I/O 密集型节点场景下具备高并发低内存开销。
- 图状态跃迁由轻量 `synchronized(lock)` + `AtomicInteger inFlight` 保护；持久化与推送回调通过 `ExecutionEventListener` 注入，且 `onNodeSkipped` 等回调均在**锁外触发**，避免数据库或网络 I/O 拖慢调度锁。

### 4. 节点快照的「预建行 + 按主键更新」策略
在 `WorkflowExecutionService.dryRunDraft()` 中：
1. 启动调度前，先按 `topologicalOrder` 预先插入所有 `wf_node_execution` 行（状态 `PENDING`）并缓存 `nodeId -> rowId`；
2. 节点运行进入 `RUNNING / SUCCESS / SKIPPED / FAILED` 时，监听器直接按主键 `updateById` 写入输入/输出 JSON、耗时与错误信息。

好处：既避免并发写入触发唯一索引冲突，又天然保证按 `id ASC` 查询出的节点快照严格符合拓扑顺序。

### 5. 纵深防御安全设计
- **无状态鉴权**：采用自包含 HS256 JWT（`JwtTokenProvider`），使用 `MessageDigest.isEqual` 常量时间比对签名，同时支持 Header `Bearer` 与 Query `?token=`（为 M3 的 SSE `EventSource` 预留）。
- **表达式沙箱**：`SafeExpressionEvaluator` 在解析前正则拦截 `T(...)`、`new `、`getClass`、`Runtime`、`ProcessBuilder`、`@bean` 及超长表达式，执行期仅使用 `SimpleEvaluationContext` + 自定义只读 `ReadOnlyMapAccessor`（零方法解析器），彻底阻断 SpEL RCE。
- **密钥托管准备**：内置 `AesGcmCryptoUtil`（AES-256-GCM 随机 12 字节 IV + 128-bit 认证标签），供 M4 加密凭证库使用。

---

## 三、数据模型总览（Flyway `V1__init_schema.sql`）

| 表名 | 职责 | 关键设计点 | 当前状态 |
| :--- | :--- | :--- | :--- |
| `sys_user` | 用户与角色 | `username` 唯一索引，BCrypt 密码哈希 | M1 已启用 |
| `wf_workflow` | 工作流主表 | 存可编辑 `draft_graph_json`、`webhook_token`、Cron 配置 | M1 已启用 |
| `wf_workflow_version` | 不可变发布版本 | `(workflow_id, version_no)` 唯一索引，改草稿不污染线上实例 | M3/M4 启用 |
| `wf_execution` | 执行实例主表 | 记录 `trigger_type`、`parent_execution_id`（续跑关联）、总耗时 | M2 已启用 |
| `wf_node_execution` | 节点执行快照 | `(execution_id, node_id)` 唯一索引，存 `input_json` / `output_json` / `reused` | M2 已启用 |
| `wf_credential` | 加密凭证库 | AES-256-GCM 密文 + 前端脱敏预览 | M4 启用 |
| `wf_template` | 内置演示模板 | 预置 3 套可一键导入展示流 | M5 启用 |

---

## 四、演进预留点（M3～M5）

- **M3（实时与容错）**：`DagScheduler` 已预留 `reusedResults` 快路径参数与 `ExecutionEventListener`，可直接叠加指数退避重试、从失败节点断点续跑，以及基于 Redis Pub/Sub + `SseEmitter` 的画布实时推流。
- **M4（自动化与 AI）**：基于 `NodeExecutor` SPI 零侵入扩展 `LLM_CHAT` / `NOTIFY` / `DELAY` 节点，接入动态 Cron 调度（Redis 分布式防重锁）与 Webhook 网关（Redis 幂等 + Lua 令牌桶限流）。
- **M5（模板与观测）**：落地内置演示模板与 ECharts 运行统计看板。
