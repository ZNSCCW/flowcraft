# FlowCraft

基于 **DAG（有向无环图）** 的可视化自动化与 AI 工作流编排平台。

## 技术栈
- **后端**：Java 21 + Spring Boot 3.5 + MyBatis-Plus + MySQL 8.4 + Flyway + Redis 7.4 + Spring Security (JWT)
- **前端**：Vue 3 + TypeScript + Vite 6 + Pinia + Vue Router + Element Plus + Vue Flow

## 文档导航
- [系统架构与核心设计](docs/architecture.md)（分层架构、双计数器防 Join 死锁算法、7 张表设计与安全沙箱）
- [节点协议、模板插值与表达式规范](docs/node-and-expression.md)（画布 JSON、节点配置、`{{node.data}}` 规则与 SPI 扩展指南）
- [REST API 接口文档](docs/api.md)（认证、工作流管理、DAG 校验、试运行与快照查询）

## 快速启动（本地开发）

1. 复制环境变量配置并启动 MySQL（默认映射端口 `3307`，避开本机 `3306`）与 Redis（`6379`）：
   ```bash
   cp .env.example .env
   docker compose up -d
   ```

2. 启动后端（默认端口 `8080`，Flyway 会自动建表）：
   ```bash
   cd backend
   mvn spring-boot:run
   ```

3. 启动前端（默认端口 `5173`，自动代理 `/api` 到后端）：
   ```bash
   cd frontend
   pnpm install
   pnpm dev
   ```

## 开发里程碑
- [x] **M1**：工程骨架、Flyway 7 张核心表、无状态 JWT 认证、Vue 3 + TypeScript + Vue Flow 画布基础工作台
- [x] **M2**：DAG 图模型与 Kahn 环检测、模板插值与只读 SpEL 沙箱、首批节点 SPI（Manual / IF / HTTP）、入度并发调度与跳过传播、执行快照落库与前端试运行闭环
- [ ] **M3**：SSE 实时画布高亮、节点超时/指数退避重试、快照与断点续跑
- [ ] **M4**：动态 Cron 调度（Redis 分布式锁）、Webhook 网关（幂等与 Lua 限流）、加密凭证与 LLM/Notify/Delay 节点
- [ ] **M5**：内置 3 套一键演示模板、ECharts 统计大盘、单元测试与文档完善
