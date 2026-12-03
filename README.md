# FrameRead

FrameRead 是基于 Java 21、Spring Boot 和 Vue 3 的长视频理解与分析平台。用户登录后可以上传或分片续传本地视频，也可以导入公开可获取的 Bilibili、YouTube 单视频链接。

系统使用平台字幕或 ASR，结合关键帧和 OCR 构建视频上下文。通用、学习、审查和创作四种 Agent 模式生成带时间证据的结构化分析报告。用户在 Web 工作区查看报告和进度、定位原片、检索证据、连续追问、反馈、修改计划或导出；浏览器扩展提供视频导入、分析进度、报告和原片定位。

## 工程结构

| 位置 | 职责 |
| --- | --- |
| `server/` | Spring Boot HTTP/SSE 服务、媒体与 Agent 编排、RocketMQ 消费、持久化与恢复 |
| `client/` | Vue 3/Vite Web 工作区 |
| `extension/` | Manifest V3 浏览器扩展 |
| `docker-compose.yml`、`rocketmq/`、`.env.example` | 中间件编排、Broker 配置和环境样例 |
| `scripts/`、`.github/workflows/` | 启动脚本和 CI |

MySQL、MyBatis-Plus 和 Flyway 管理业务数据与 Checkpoint。Redis/Redisson 提供会话、缓存和协调，RocketMQ 投递异步分析，MinIO 保存媒体资源，Qdrant 支持证据检索。

### 启动方式

- **Docker 全容器一键启动（推荐体验）**：复制 `.env.example` 为 `.env`，替换示例密码并填入模型凭证后执行：
  ```bash
  docker compose -f docker-compose.yml -f docker-compose.app.yml --env-file .env up -d --build
  ```
  该命令会自动构建后端、前端与受限外链下载镜像（`frameread-source:2026.10.26`）；完成后打开 `http://127.0.0.1:5173/` 即可同时体验本地视频上传与公开视频链接导入（后端 API 映射至 `http://127.0.0.1:9090`）。
- **宿主机开发启动**：应用与 FFmpeg、OCR 运行在宿主机，中间件由基础 `docker-compose.yml` 启动。Windows 原生启动见[本地运行说明](docs/deployment/windows-local.md)，Bash 入口为 `scripts/dev-up.sh`；链接获取的部署条件与验证依据见 [SPEC 的运行说明](docs/prototype/SPEC.md#spec-verification)。

## 项目文档

- [产品需求 PRD V3](docs/prototype/PRD.v3.md) 规定完整产品范围、业务流程与验收标准。
- [全局技术 SPEC](docs/prototype/SPEC.md) 规定模块职责、API、数据、异步恢复和运行契约。
- [模块地图](.scratch/frameread-v1/map.md) 定位模块职责、依赖和 Decision Ticket。
- [正式 S0～S12 交付计划](.scratch/frameread-v1/delivery-plan.md) 是阶段编号、范围、真实前置和需求覆盖的唯一权威，包含切片由来及[阶段使用流程](.scratch/frameread-v1/delivery-plan.md#development-rules)；通用规则见 [AGENTS.md](AGENTS.md#ai-coding工作流)。
- [领域术语](GLOSSARY.md) 统一业务对象和用户操作的含义。
