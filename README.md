<p align="center">
  <img src="./docs/assets/readme/hero.svg" width="100%" alt="FrameRead — Read Beyond the Frame：将本地视频或公开单视频链接转化为带时间证据的结构化知识报告">
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Java-21-1d4ed8?style=flat-square&logo=openjdk&logoColor=white" alt="Java 21">
  <img src="https://img.shields.io/badge/Spring%20Boot-3.5.9-2563eb?style=flat-square&logo=springboot&logoColor=white" alt="Spring Boot 3.5.9">
  <img src="https://img.shields.io/badge/Vue-3.5-3b82f6?style=flat-square&logo=vuedotjs&logoColor=white" alt="Vue 3.5">
  <img src="https://img.shields.io/badge/LangChain4j-1.16-1e40af?style=flat-square" alt="LangChain4j 1.16">
  <img src="https://img.shields.io/badge/Extension-Manifest%20V3-334155?style=flat-square&logo=googlechrome&logoColor=white" alt="Chrome Manifest V3">
  <img src="https://img.shields.io/badge/Deploy-Docker%20Compose-0f172a?style=flat-square&logo=docker&logoColor=white" alt="Docker Compose">
</p>

<p align="center">
  <a href="#核心能力">核心能力</a> ·
  <a href="#四模式-agent-与双端分工">四模式 Agent</a> ·
  <a href="#核心分析与恢复流水线">分析流水线</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#系统架构与工程亮点">系统架构</a> ·
  <a href="#技术栈与工程结构">工程结构</a> ·
  <a href="#文档导航">文档导航</a>
</p>

---

**FrameRead** 是面向个人自托管 / 单机环境的长视频多模态理解与证据溯源分析平台。用户登录后可上传或分片续传本地视频，也可导入 Bilibili、YouTube 等公开单视频链接；系统优先采用同源平台字幕（无有效字幕时回退分段 ASR），结合关键帧去重与 OCR 构建固定 `VideoContext`，经混合检索与四模式 Agent 生成带时间戳证据的结构化 Markdown 报告，并在 Web 工作区与 Chrome MV3 扩展间共享同一套后端处理与恢复能力。

## 核心能力

- **双通道媒体接入与隔离抓取**：支持本地视频直传（最大 2 GiB）与分片断点续传（`uploadId` 与媒体落库同事务唯一绑定）；支持 Bilibili（`/video/BV...`、`/video/av...`、`b23.tv` 含默认或指定分 P）、YouTube（`/watch`、`/shorts`、`youtu.be`）及其他公网 HTTP(S) 单视频导入，显式拒绝纯播放列表、频道与合集。外链抓取在受限容器镜像 `frameread-source:2026.10.26` 内执行，并逐跳校验公网 IP。
- **固定材料 `VideoContext`（字幕优先零 ASR）**：媒体首次分析按「人工 → 自动 → 未知（组内中文 → 英文 → 其他）」自动筛选同源字幕；命中有效字幕时**同目的 ASR 调用为零**，无有效字幕时再回退 FFmpeg 分段切音与 HTTP ASR；同步完成关键帧去重与 Tesseract OCR（`eng` / `chi_sim`）并持久化固定材料，后续检索、追问与修订共享同一输入来源。
- **同源混合检索与自动降级**：基于同一份固定材料构建分块、摘要、关键词与 Qdrant 向量索引（按索引代次隔离）；未配置 Embedding 凭证时自动降级为同源本地关键词与 OCR 检索，保障分析主链路可用。
- **可溯源分析工作区与多格式导出**：Web 工作区遵循 [DESIGN.md](DESIGN.md)「曜石冰蓝」视觉规范，支持 SSE 实时进度与阶段轨迹、点击 `[04:18]` 时间戳定位原片、视频证据检索、连续追问（显式区分**视频证据**、**推断**与**片外补充**，片外补充不回写正式报告）、赞/踩反馈、按计划修订重跑，以及导出分析报告（`.md`）、转写文本（`.txt`）与原片音频（`.mp3`）。

## 四模式 Agent 与双端分工

提交分析前，前端选择 `AUTO` 会先经 `POST /analysis/route` 由模型判定具体模式（失败或触发限流时安全回退至 `GENERAL`），确保读写两端作用域一致：

| 模式 | 适用场景 | 除核心结论、时间证据与建议外的专属结构化产出 |
| --- | --- | --- |
| **`GENERAL`**（通用分析） | 快速掌握视频核心观点与脉络 | 聚焦主线总结、时间戳证据与行动建议（默认与兜底模式） |
| **`LEARNING`**（学习复习） | 课程、讲座、技术分享精读 | `outline` 知识点大纲 · `keypoints` 重点难点 · `quiz` 自测题及答案 · `pitfalls` 易错点 |
| **`REVIEW`**（内容审查） | 评测、科普、观点类视频事实核查 | 强化 Critic 质疑：`fallacies` 逻辑漏洞 · `exaggerations` 夸大表述 · `omissions` 遗漏点 · `doubtful` 存疑结论及理由 |
| **`CREATION`**（内容创作） | 二创拆解、脚本复盘、切片选题 | `highlights` 带起止时码爆点片段 · `titles` 备选标题 · `intro` 简介文案 · `script` 口播脚本要点 |

### Web 工作区 vs Chrome MV3 扩展

| 能力维度 | Web 工作区（`client/`） | Chrome MV3 扩展（`extension/`） |
| --- | --- | --- |
| 账号与鉴权 | 注册、登录、登出（Bearer 24h 会话） | 登录、登出、401 自动回登录态（账号在 Web 端注册） |
| 视频接入 | 本地分片断点续传 + 外链导入（导入后手动发起分析） | 自动抓取当前视频页链接或手动粘贴，导入后自动串接分析 |
| 进度与报告 | SSE 实时进度与阶段轨迹、Markdown 报告阅读、作用域目录切换 | 侧边栏 SSE 五阶段时间线、结构化报告卡片、断线回查恢复 |
| 原片定位 | 内置播放器点击时码即时跳转（MinIO 预签名播放） | 核对同视频同 P 后点击时码跳转原平台页面（`b23.tv` 短链暂不支持原页跳转） |
| 深度交互与导出 | 证据检索、连续追问、反馈、计划修订、导出 `.md` / `.txt` / `.mp3` | 聚焦轻量采集与阅读，暂不含本地上传、追问、修订与导出 |

## 核心分析与恢复流水线

<p align="center">
  <img src="./docs/assets/readme/pipeline.svg" width="100%" alt="FrameRead 核心异步分析与恢复流水线：作用域受理、RocketMQ 投递与 MySQL 执行租约、字幕优先固定材料构建、混合检索、四模式 Planner/Executor/Critic 闭环、Checkpoint 落盘与 SSE 推送及失败台账管理员重放">
</p>

- **作用域幂等受理**：分析按 `(mediaId, normalizedGoal, actualMode)` 确定作用域。普通重发命中适用报告直接返回 `200`；新任务经 RocketMQ 确认或消费者持久领取后返回 `202`；活动冲突返回 `409` 并接续既有进度；重开与导出严格只读且零模型调用。
- **持久化租约与代次防过时写回**：消费者通过 MySQL 行锁与 `agent_checkpoints` 持久化记录领取执行代次，并由心跳线程定时续期租约，按受理代次与执行代次校验写回，阻止失联的旧执行者覆盖新状态。
- **有界恢复与失败台账**：应用层最多执行 3 次有效消费尝试；调用次数、时长、Token 或估算成本触顶时以 `BUDGET_EXHAUSTED` 独立收敛（不写入失败台账、不进入死信主题或管理员重放；达最大校验轮次则带警告完成）；重试耗尽或永久失败任务进入死信主题与失败台账，支持管理员鉴权幂等重放。

## 快速开始

### 前置要求

| 启动方式 | 必需环境 | 说明 |
| --- | --- | --- |
| **Docker 全容器一键启动（推荐）** | Docker Engine（Compose v2，Linux containers） + 外部大模型 API 凭证 | 自动构建前后端、FFmpeg/Tesseract 与受限外链镜像，宿主机无需额外装运行时 |
| **宿主机本地开发** | JDK 21+ · Node.js 22+ · Docker · FFmpeg/ffprobe · Tesseract（含 `eng` / `chi_sim`） | Windows 另需 PowerShell 7.5+；**无需**本地安装 Whisper，宿主机亦无需装 Python/`yt-dlp` |

### 方式一：Docker 全容器一键启动（推荐体验）

1. 在仓库根目录复制环境样例并编辑 `.env`：
   ```bash
   cp .env.example .env
   ```
   - 将所有 `change-*` 占位密码（MySQL、Redis、MinIO、Qdrant）替换为本地密钥；
   - 填入外部模型凭证：沿用 SiliconFlow 只需填写 `SILICONFLOW_API_KEY`，或按 `.env.example` 注释分别配置独立的 `LLM_*`、`ASR_*`、`EMBEDDING_*`。
2. 构建并启动全部中间件、前后端与受限外链镜像（`frameread-source:2026.10.26`）：
   ```bash
   docker compose -f docker-compose.yml -f docker-compose.app.yml --env-file .env up -d --build
   ```
3. 打开 **`http://127.0.0.1:5173/`** 注册并登录，即可上传本地视频或导入公开视频链接并手动发起分析（后端 API 映射至 `http://127.0.0.1:9090`，健康检查 `GET /health`）。

> [!IMPORTANT]
> - `.env` 仅保存在本地，严禁提交到 Git。
> - 全容器模式通过向后端容器挂载 `/var/run/docker.sock` 与共享卷按次拉起受限外链下载容器 `frameread-source:2026.10.26`。挂载 `/var/run/docker.sock` 等价于授予宿主机 Docker 守护进程控制权，仅适用于受信任的个人自托管 / 单机环境，切勿在多租户或不受信任宿主机上直接暴露。
> - `frameread-source` 仅在可信初始化进程建立 `netns/nftables` 并完成降权（UID `65534`、`no-new-privs`）前需要 8 项 Linux capabilities（`NET_ADMIN`、`SYS_ADMIN`、`SETUID`、`SETGID`、`CHOWN`、`DAC_OVERRIDE`、`KILL`、`SYS_PTRACE`）及 `--security-opt seccomp=unconfined`；在 rootless Docker 或禁止上述能力与 seccomp 策略的受限 Docker 环境中，外链下载会按契约返回 `503 SOURCE_FETCH_UNAVAILABLE`（不会回退调用宿主机 `yt-dlp`）。
> - 默认单次分析时长预算 `AGENT_MAX_DURATION_MS=120000`；处理较长视频时若触发预算终止，可在 `.env` 中调大（如 `600000`）后重启后端。

### 方式二：宿主机本地开发

基础 [docker-compose.yml](docker-compose.yml) 仅在 `127.0.0.1` 启动中间件，应用与媒体工具运行于宿主机：

- **Linux / macOS（Bash）**：
  ```bash
  ./scripts/dev-up.sh                                  # 检查环境、启动中间件并初始化 RocketMQ Topic
  set -a && source .env && set +a
  (cd server && ./mvnw spring-boot:run)                # 启动后端 (:9090)
  (cd client && npm ci && npm run dev)                 # 启动前端 (:5173)
  ```
- **Windows 原生**：
  ```powershell
  ./scripts/dev-up.ps1 -StartBackend                   # 启动中间件并前台运行后端
  ```
  另开 PowerShell 7.5+ 终端加载 `./scripts/import-env.ps1` 后在 `client/` 执行 `npm ci` 与 `npm run dev -- --host 127.0.0.1 --port 5173 --strictPort`。完整路径参数与排查步骤见 [Windows 本地运行指南](docs/deployment/windows-local.md)。

### Chrome MV3 浏览器扩展加载

1. 使用 Chrome 114+ 打开 `chrome://extensions`，开启右上角「开发者模式」，点击「加载已解压的扩展程序」并选择仓库的 `extension/` 目录；
2. 复制实际加载后的扩展 ID，将 `chrome-extension://<实际扩展ID>` 追加到 `.env` 的 `CORS_ALLOWED_ORIGINS`（保留原有 Web 地址）并重启后端；
3. 在 Bilibili 或 YouTube 视频页点击扩展图标打开侧边栏即可登录并一键提交分析。自定义后端端口与手动验收清单见 [extension/README.md](extension/README.md)。

<details>
<summary><strong>展开：本地回环端口速查表</strong></summary>

| 服务 | 默认本地地址 | 用途 |
| --- | --- | --- |
| Web 工作区（Nginx / Vite） | `127.0.0.1:5173` | 前端工作区入口（全容器模式下反代后端 API 与 SSE） |
| Spring Boot 后端 | `127.0.0.1:9090` | HTTP API、SSE 事件流与 `/health` 健康检查 |
| MySQL 8.0 | `127.0.0.1:3307` | 业务主表、分片会话、执行租约/Checkpoint 与失败台账（库 `media_db`） |
| Redis 7.4 | `127.0.0.1:6379` | Bearer 会话、Redisson 限流、热数据缓存与 SSE Pub/Sub 通知 |
| Qdrant v1.18.2 | `127.0.0.1:6333` | 固定材料分块向量检索（默认集合 `video_chunks`） |
| MinIO | `127.0.0.1:9000` / `9001` | 对象存储 API（预签名播放）与管理控制台 |
| RocketMQ 5.3.4 | `127.0.0.1:9876` / `10911` / `10909` | NameServer、Broker 与 Broker VIP（约束 `VIP = Broker - 2`） |

</details>

<details>
<summary><strong>展开：进阶配置（独立模型供应商 / 宿主机外链镜像 / B 站字幕登录态 / MinIO 构建）</strong></summary>

- **独立模型供应商配置**：`.env` 支持分别配置 OpenAI 兼容 LLM、独立 HTTP ASR（如 DeepSeek ASR，空 `ASR_MODEL=` 会省略请求体 `model` 字段）与 Embedding（支持 `openai` 与火山方舟 `ark-multimodal` 协议）。独立配置优先于共享的 `SILICONFLOW_API_KEY`；显式留空会禁用对应适配器。缺失 Embedding 凭证时系统会自动降级为同源关键词/OCR 检索。
- **宿主机开发开启外链导入**：全容器编排已自动构建受限外链镜像；宿主机模式如需启用外链下载，须先执行：

  ```bash
  docker build -f scripts/source-runtime/Dockerfile -t frameread-source:2026.10.26 .
  ```

  并在 `.env` 中设置 `SOURCE_RUNTIME_IMAGE=frameread-source:2026.10.26`。未配置时外链导入会显式返回 `SOURCE_FETCH_UNAVAILABLE`，不会回退调用宿主机 `yt-dlp`。
- **Bilibili 可选字幕登录态**：默认匿名抓取；如需使用本人登录态拉取公开视频的字幕元数据，可通过 `BILIBILI_COOKIE_FILE` 指向 Git 忽略目录中的单行 Cookie 文件（仅向核验后的字幕元数据初始请求发送，不挂载进下载容器）。安全规范见 [本地 Bilibili 字幕登录态](docs/deployment/bilibili-subtitles.md)。
- **MinIO 本地镜像构建**：若默认 Quay MinIO 镜像拉取受阻，可运行 `./scripts/build-minio.sh` 或 `./scripts/build-minio.ps1` 校验官方二进制摘要后本地构建，并在 `.env` 中设置 `MINIO_IMAGE` 覆盖。

</details>

<details>
<summary><strong>展开：本地测试与安全停止命令</strong></summary>

```bash
# 后端单元测试（Windows 使用 ./mvnw.cmd test）
cd server && ./mvnw test

# Web 前端单测与生产构建
cd client && npm test && npm run build

# Chrome MV3 扩展单测（Node 22+）
cd extension && node --test

# 安全停止中间件（保留持久化数据卷；切勿用 down -v 替代常规停止）
docker compose stop

# 使用全容器部署时，在仓库根目录停止应用和中间件
docker compose -f docker-compose.yml -f docker-compose.app.yml --env-file .env stop
```

</details>

## 系统架构与工程亮点

```mermaid
flowchart TB
  subgraph Clients["客户端入口"]
    Web["Web 工作区<br/>Vue 3 / Vite"]
    Ext["Chrome MV3 扩展<br/>Side Panel"]
  end

  subgraph App["Spring Boot 3.5 模块化单体（Java 21 / Undertow）"]
    API["HTTP / SSE 入口<br/>鉴权与限流"]
    Media["媒体接入与<br/>受限来源适配"]
    Context["固定材料 VideoContext<br/>与混合检索"]
    Agent["四模式 Agent<br/>Planner / Executor / Critic"]
    Consumer["RocketMQ Consumer<br/>与租约恢复协调"]
  end

  subgraph Storage["存储、消息与缓存"]
    MySQL["MySQL 8.0<br/>业务 / 租约 / Flyway"]
    Redis["Redis 7.4<br/>会话 · Redisson 限流<br/>热缓存 · SSE Pub/Sub"]
    MQ["RocketMQ 5.3<br/>分析与死信主题"]
    MinIO["MinIO<br/>对象存储"]
    Qdrant["Qdrant 1.18<br/>向量检索"]
  end

  subgraph External["隔离执行与外部模型"]
    SourceBox["frameread-source<br/>受限外链容器"]
    Models["外部 LLM / ASR<br/>Embedding API"]
  end

  Web -->|"HTTP / SSE"| API
  Ext -->|"HTTP / SSE"| API
  API --> Media
  API --> Context
  API --> Agent
  API --> Redis
  API --> MySQL
  API -->|"分析投递"| MQ
  Consumer -.->|"拉取消费 / 死信"| MQ
  Consumer --> MySQL
  Consumer --> Redis
  Consumer --> Context
  Consumer --> Agent
  Media -->|"按次隔离执行"| SourceBox
  Media --> MinIO
  Media --> MySQL
  Context --> Media
  Context --> MySQL
  Context --> MinIO
  Context --> Qdrant
  Context --> Models
  Agent --> Context
  Agent --> Models
  Agent --> MySQL
```

### 核心工程与可靠性设计

1. **受限外链抓取与 SSRF 纵深防御**：Java 侧通过 OkHttp 自定义 DNS 逐跳校验公网 IP（禁用自动跳转与环境代理，拦截私网/回环/保留段），媒体下载在隔离镜像 `frameread-source:2026.10.26` 中按单文件 2 GiB / 任务临时空间 6 GiB 边界执行，并通过 `url_import_preparations` 持久化发布前准备与清理责任（见 [SPEC §8.3](docs/prototype/SPEC.md#spec-network)、[ADR 0006](docs/adr/0006-persist-url-import-preparation.md)）。
2. **分片上传会话持久化与唯一绑定**：分片状态先行写入 `upload_sessions`，完成合并时将 `uploadId` 与 `media_files` 同事务唯一绑定并维护资源清理清单，保障断点续传、重复提交幂等及逻辑删除后的资源清理一致性（见 [ADR 0005](docs/adr/0005-persist-upload-sessions-before-media.md)）。
3. **三层异步恢复与过时写回拦截**：结合 RocketMQ 投递确认、MySQL 行锁与持久化执行租约心跳续期（`agent_checkpoints` + `MaterialLeaseHeartbeat`）及受理/执行代次校验，对未知模型调用采用有界重试，并由死信队列与失败台账承接终态异常（见 [ADR 0003](docs/adr/0003-retry-an-unconfirmed-model-call.md)、[ADR 0004](docs/adr/0004-bound-video-task-admission.md)）。
4. **多轮 Agent 闭环、硬预算与证据分界**：编排 `Planner → Executor → Critic` 多轮生成与证据核验（达轮次上限未通过则带警告完成），叠加调用次数、时长、Token 与估算成本硬预算及模型调用账本（`analysis_model_calls`）；连续追问显式区隔视频证据、推断与片外补充（见 [ADR 0002](docs/adr/0002-keep-background-knowledge-in-qa.md)）。
5. **跨媒体同源复用与工程验证体系**：同用户跨媒体复用在核验来源指纹与规则版本后实际复制对象资源至目标媒体，实现删源解耦；仓库配置了 4-Job GitHub Actions CI（`engineering` / `backend` / `frontend` / `extension`），S0～S10 及 S12 独立实例功能工程验收（含真实中间件、双平台字幕零 ASR、Web/MV3 原生时码跳转与 2 GiB 大文件合并）均已签收，详见 [S12 验收记录](.scratch/frameread-v1/s12-execution.md)。

> [!NOTE]
> **当前实现边界与已知限制**
>
> - 本项目以**个人自托管 / 单机资源**为交付边界，未面向云原生分布式集群或高并发生产 SLA 设计。
> - 管理员失败分析台账查询与幂等重放（`/admin/failed-analysis`）后端接口已完整实现，当前通过 API 调用，Web 前端暂未提供独立管理面板。
> - 主界面与扩展侧栏已按 [DESIGN.md](DESIGN.md) 落地「曜石冰蓝」视觉与轻动效，但 D1 前端完整体验验收（`A3-21`）仍在后续收口待办中。

## 技术栈与工程结构

### 核心技术栈

| 分层 | 组件与精确版本 |
| --- | --- |
| **后端核心** | Java 21 · Spring Boot `3.5.9`（Undertow） · MyBatis-Plus `3.5.9` · Flyway（`V1`～`V14` 共 7 张表） · OkHttp `4.12.0` · Fastjson2 `2.0.43` |
| **AI 与媒体处理** | LangChain4j OpenAI `1.16.3` · FFmpeg / ffprobe · Tesseract OCR（`eng` / `chi_sim`） · 受限下载镜像 `frameread-source:2026.10.26`（`yt-dlp`） |
| **存储与中间件** | MySQL `8.0` · Redis `7.4` / Redisson `3.52.0` · Apache RocketMQ `5.3.4`（Starter `2.3.0`） · MinIO `RELEASE.2025-09-07T16-13-09Z`（SDK `8.5.7`） · Qdrant `v1.18.2` |
| **前端与扩展** | Vue `^3.5.24`（锁定 `3.5.26`） · `rolldown-vite` `7.2.5` · `marked` `17.0.1` · Nginx `1.27` · Chrome Manifest V3（原生 ESM，与 Web 共享 `extension/lib/`） |
| **工程与质量保障** | Docker Compose（中间件层 + 全容器叠加层） · Maven Wrapper `3.3.4`（Maven `3.9.12`） · GitHub Actions 4-Job CI |

### 工程目录结构

```text
FrameRead/
├── server/                         # Spring Boot 3.5 模块化单体后端与 Dockerfile
│   └── src/main/
│       ├── java/com/example/server/
│       │   ├── controller/         # HTTP/SSE 入口（用户、媒体、转写导出、分析、管理员）
│       │   ├── consumer/           # RocketMQ 异步分析消费者与租约恢复
│       │   ├── service/            # 媒体接入、source/ 外链适配、上下文、检索、mode/ 四模式 Agent
│       │   ├── mapper/ · entity/   # MyBatis-Plus 持久化映射与实体
│       │   └── config/ · utils/    # 鉴权拦截、基础设施装配与外部模型/存储适配
│       └── resources/              # application.properties、db/migration/（Flyway V1~V14）与 evaluation/ Golden 样例
├── client/                         # Vue 3 Web 工作区、Nginx 反代配置与 Dockerfile（复用 extension/lib/）
├── extension/                      # Chrome MV3 侧边栏扩展、lib/ 共享解析模块与 node:test 单测
├── scripts/                        # 启停脚本（Bash/PS1）、source-runtime/ 受限下载镜像与 S12 验收工具
├── docker-compose.yml              # 基础设施中间件编排（MySQL / Redis / Qdrant / MinIO / RocketMQ）
├── docker-compose.app.yml          # 全容器化前后端与受限外链镜像叠加编排
├── rocketmq/ · docker/             # Broker 配置与 MinIO 本地构建 Dockerfile
├── docs/                           # PRD / SPEC / ADR / 部署指南 / 视觉演示归档与 README 视觉资产
├── DESIGN.md · GLOSSARY.md         # 唯一官方视觉与动效规范 · 领域术语表
└── .github/workflows/ci.yml        # 四并发任务 CI（工程脚本 / 后端 / 前端 / 扩展）
```

## 文档导航

### 核心产品、设计与架构文档

| 文档 | 说明 |
| --- | --- |
| [产品需求 PRD V3](docs/prototype/PRD.v3.md) | 完整产品范围、业务旅程、异常行为与 A3 验收矩阵 |
| [全局技术 SPEC](docs/prototype/SPEC.md) | 10 模块职责接口、分析作用域、事务提交、异步恢复与[验证契约](docs/prototype/SPEC.md#spec-verification) |
| [需求与规格追踪索引](docs/prototype/PRD_SPEC_Traceability.md) | PRD 需求、A3 验收项与技术模块责任映射 |
| [视觉与动效设计规范 DESIGN.md](DESIGN.md) | 项目唯一官方视觉规范（「曜石冰蓝」色板、字体、品牌与帧尘动效） |
| [领域术语表 GLOSSARY.md](GLOSSARY.md) | 统一业务对象、分析作用域、状态与恢复词汇 |
| [架构决策记录 `docs/adr/`](docs/adr/) | [0002 追问证据分界](docs/adr/0002-keep-background-knowledge-in-qa.md) · [0003 未知调用有界重试](docs/adr/0003-retry-an-unconfirmed-model-call.md) · [0004 作用域受理与恢复](docs/adr/0004-bound-video-task-admission.md) · [0005 上传会话持久化](docs/adr/0005-persist-upload-sessions-before-media.md) · [0006 外链准备责任](docs/adr/0006-persist-url-import-preparation.md) |
| [部署与配置指南 `docs/deployment/`](docs/deployment/) | [Windows 本地运行说明](docs/deployment/windows-local.md) · [本地 Bilibili 字幕登录态](docs/deployment/bilibili-subtitles.md) · [Chrome 扩展说明](extension/README.md) |

<details>
<summary><strong>展开：交付计划、工程验收与协作规范（进阶）</strong></summary>

- [模块地图](.scratch/frameread-v1/map.md)：10 模块职责矩阵、依赖关系与 Decision Ticket 追溯。
- [正式 S0～S12 交付计划](.scratch/frameread-v1/delivery-plan.md)：阶段范围、真实前置与[阶段使用流程](.scratch/frameread-v1/delivery-plan.md#development-rules)。
- [S12 独立实例验收记录](.scratch/frameread-v1/s12-execution.md)：全产品功能工程验收环境、样本与复核证据。
- [项目开发协作规范 AGENTS.md](AGENTS.md#ai-coding工作流)：仓库 AI Coding 工作流、Git 规范与自审验证约束。
- [视觉与动效方案离线归档](docs/frontend/style-explorer.html)：历史视觉风格与 4 套主界面动效对比原型。

</details>
