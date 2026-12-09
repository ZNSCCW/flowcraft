# FlowCraft

基于 **DAG（有向无环图）** 的可视化自动化与 AI 工作流编排平台。

## 技术栈
- **后端**：Java 21 + Spring Boot 3.5 + MyBatis-Plus + MySQL 8 + Flyway + Redis 7 + Spring Security (JWT)
- **前端**：Vue 3 + TypeScript + Vite 6 + Pinia + Vue Router + Element Plus + Vue Flow

## 快速启动（本地开发）

1. 复制环境变量配置并启动 MySQL & Redis：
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
- [x] **M1**：工程骨架、Flyway 核心库表、JWT 认证、Vue 3 + TypeScript + Vue Flow 画布基础工作台
- [ ] **M2**：DAG 解析与环检测、并发调度引擎、首批节点（Manual / HTTP / IF）与试运行闭环
- [ ] **M3**：SSE 实时画布高亮、节点超时/指数退避重试、快照与断点续跑
- [ ] **M4**：动态 Cron 调度（Redis 分布式锁）、Webhook 网关（幂等与 Lua 限流）、加密凭证与 LLM/Notify/Delay 节点
- [ ] **M5**：内置 3 套一键演示模板、ECharts 统计大盘、单元测试与文档完善
