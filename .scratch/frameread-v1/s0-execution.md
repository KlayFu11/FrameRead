# S0 执行与运行验收记录

日期：2026-11-19～2026-11-20。分支：`feat/frameread-java`。源码基准：`84ef4a475b8a2349f71af6eecc43284f8443b2c1`；本记录与 S0 实现一并形成本地提交，未 push。

**状态：S0 的 Windows 本地视频主链复现已通过，既有回归、运行初值及后续缺口已登记。** 这不代表 S1～S12、完整 A3 或双平台部署已验收。范围以[交付计划 S0](delivery-plan.md#delivery-slices)为准；模块接缝见[对齐记录](s0-alignment.md)，启动命令见[Windows 本地运行](../../docs/deployment/windows-local.md)。

## 本次实现

- `application.properties` 与模型适配器分离 LLM、ASR、Embedding 的凭证和 URL，仅在独立键未定义时回退到原 SiliconFlow 配置。保留原模型默认值；显式空凭证不会借用另一个服务的 key。
- ASR 音频改为 60 秒分片、单声道 16 kHz PCM WAV，允许省略空的 `model` 字段，兼容本次实际 DeepSeek ASR 协议。FFmpeg 导出 MP3 的原入口保留。
- 增加 PowerShell 环境加载、Windows 启动和同版本 MinIO 官方二进制构建入口。环境按数据解析并保留空值，不执行配置内容；脚本不修改系统 PATH。Compose 通过可选 `MINIO_IMAGE` 覆盖保留原固定镜像。
- 补充适配测试、启动说明及本记录；忽略运行数据、工具和用户视频目录。保留用户原有 `.gitignore` 修改及 7 个历史 Python worktree，没有集成它们。

没有提前实施 S1～S9 的公共契约增量，没有修改冻结 PRD、SPEC、ADR、Decision Ticket 01 或指令文件。

## 环境、配置与样本

| 项目 | 实际使用与验证 |
| --- | --- |
| 宿主工具 | PowerShell 7.6.9；Temurin JDK 21.0.13+9；Node 24.19.0 / npm 11.17.0；Maven wrapper 3.9.12；FFmpeg/ffprobe 9.0.2；Tesseract 5.5.3.20260724，`eng`、`chi_sim` 可用。便携工具位于 Git 忽略的 `runtime/s0-tools`，Node 复用本机现有安装。 |
| 中间件 | Docker Engine 29.9.2 / Compose 5.6.1；MySQL 8.0、Redis 7.4、Qdrant 1.18.2、RocketMQ namesrv/broker 5.3.4、MinIO 固定 RELEASE.2025-09-07T16-13-09Z。项目名 `frameread-java-s0`，未启动、删除或重建历史 Python 容器。 |
| 启动探针 | 最终 `scripts/dev-up.ps1` 实际通过：MySQL/Redis 健康、MinIO/Qdrant HTTP 健康、broker 注册及两个 MQ topic；后端监听 `127.0.0.1:9090`，Web 为 `127.0.0.1:5173`。三次实际应用启动均有脱敏日志。 |
| 模型 | `https://api.deepseek.com`，实际账号 `GET /models` 返回 `deepseek-flash`、`deepseek-v4-pro`，本次采用前者。真实 ASR 为 `POST /v1/tools/asr`，空 `ASR_MODEL`。Embedding 无有效服务，走既有关键词降级。 |
| 本地配置 | 真实 key 和独立生成的中间件开发凭证仅在 Git 忽略的 `.env`。本地 `AGENT_MAX_DURATION_MS` 从默认 120000 调到 600000 后重启；产品默认及预算实现、测试未改变。价格估算未配置，不能把 `estimatedCost=0` 当作免费。 |
| 完整样本 | `test_video/You Can Learn AI Agent Memory System In 12 Min _ Semantic & Episodic Memory, RAG, Vector Database.mp4`，40734676 bytes，724.565578 秒，H.264 1114×720 / AAC。SHA-256：`A4DCEF8D750E1F5FC74A5F43A32A51E17E904EF18E9B59905FA6FEAD1B9ACEE0`。 |
| 来源与授权 | [YouTube 链接](https://www.youtube.com/watch?v=mY3bR9qjZr4)由用户提供，未独立证明本地文件与该链接内容一致。用户于 2026-11-20 明确授权该视频的音频分片、ASR/OCR、目标及时码证据发往指定 DeepSeek 服务；此前因缺少明确外发授权被自动审批拒绝的请求未执行。 |
| 辅助样本 | 同视频前 55.033333 秒的 remux 片段，3805421 bytes，用于普通上传、四模式和接口边界；完整样本用于 Web 分片、13 段 ASR 和长材料分支。约 30 秒 ASR 探针实测 29.966688 秒、959012 bytes、HTTP 200、658 字符转写。 |

Quay 固定 MinIO 镜像实际返回 401；改用同版本[官方 GitHub 发布资产](https://github.com/minio/minio/releases/tag/RELEASE.2025-09-07T16-13-09Z)，核对 SHA-256 `7c5bd8512c6e966455b1d198209358b2d191c77a83ab377c4073281065fb855f` 后本地构建，实际容器版本一致。没有升级 MinIO 或执行未知安装器。DeepSeek 的文件格式及限制以[官方 ASR 文档](https://api-docs.deepseek.com/guides/asr/)为依据。

## 自动化与构建

| 入口 | 实际结果与边界 |
| --- | --- |
| `server/`：`./mvnw.cmd test` | 34 通过，0 失败、0 错误、0 跳过。含 5 项 localhost HTTP 模型适配测试。完整日志 `tmp/s0-preflight/backend-full-suite.log`。 |
| `client/`：`npm ci`、`npm test`、`npm run build` | 按 lockfile 安装 38 包；25 测试通过；Vite 构建成功，20 模块。未修改 Web 源码或削弱既有测试。 |
| `extension/`：`node --test tests/*.test.js` | 54 测试通过。属于自动化协议回归，未冒充真实 MV3 安装操作。 |
| 根目录：`./scripts/tests/import-env.test.ps1` | 6 通过，覆盖引号/URL、空值、字面量不执行、重复键、非法文件不部分应用及缺失文件。 |
| 配置与脚本 | Compose 默认/覆盖镜像均已断言；PowerShell 语法检查、显式空 LLM key 优先级检查通过；最终启动脚本经实际运行验证。 |

适配行为红灯为原实现 4 项测试中 2 失败、1 错误；实现后针对性 5 项及全量 34 项通过。依赖未下载和普通沙箱禁止 localhost mock socket 的失败作为环境问题单列，未冒充行为红灯。Maven 使用项目本地缓存与官方 Central settings；这些运行入口位于 `runtime/s0-tools`。

## 真实 API 与 Web 旅程

所有 curl 请求独立运行，响应、状态、耗时落在 `tmp/s0-preflight/api/` 后由独立 Python 解析断言。浏览器使用 Playwright 的 `frameread-s0` 隔离上下文，按实际注册、登录、上传、点击和导出操作验证。没有通过修改 Vue 状态代替用户交互。

| 场景 | 预期与实际 |
| --- | --- |
| 身份和归属 | 双 API 账号注册、登录成功；未登录及无效会话列表 401；other 读取 owner 的播放、分析状态、trace、转写状态均 403；普通用户访问失败任务 admin 入口 403。Web 第三账号实际注册/登录成功。 |
| 普通与分片上传 | API 短片普通上传成功，媒体 1；Web 完整视频 8/8 分片合并成功，媒体 2，由用户手动提交分析。浏览器文件选择器的两次选择事件另生成媒体 3，未启动其分析，该夹具行为未计作产品缺陷。 |
| 异步和重复请求 | 新分析 HTTP 202，经实际 MQ consumer 执行；同 scope 活跃重复提交 409。GENERAL 完成后重复提交 200，原 trace 和 `modelCalls=3` 保持相同。 |
| 四模式与 AUTO | GENERAL 完成；LEARNING、REVIEW、CREATION 均经真实模型生成各自模式段落并完成。AUTO 返回具体 `GENERAL`，查询未再次路由。详细响应及模式断言见本地 `api-agent-report.md`。 |
| 完整材料 | 数据库 `media:context` 有 13 个分片，13 个 transcript 均非空；trace 记录 ASR 13、OCR 20、长材料摘要 3。一次 ASR TLS 握手失败经有限重试后继续，未出现最终分片失败。 |
| 完整报告 | 第一次在默认 120 秒 Agent 预算耗尽；本地预算调整并重启后，按原媒体、目标、GENERAL 恢复，命中 context/chunks/Critic Checkpoint，未重新执行 ASR/OCR，最终带 Critic 警告完成。数据库结果阶段为 `ANALYSIS_COMPLETED_WITH_WARNINGS`。 |
| 时码与证据检索 | 实际点击报告 `01:10`，播放器 `currentTime=70`、`readyState=4`、无媒体错误。Web 证据检索返回 8 个带范围命中；接口短片检索返回 1 个命中。此处证明请求作用域下的现有检索路径，未证明 S5/S9 的来源指纹隔离。 |
| 导出 | Web Markdown 的 UTF-8 SHA-256 与接口报告一致；TXT 13363 字符；MP3 11264253 bytes，ffprobe 为 MP3、724.532245 秒。初次 45 秒下载等待超时后同一请求实际完成，未重发冒充通过。 |
| 独立转写 | API 对短片实际 POST，一次 202 后最终 COMPLETED、文本非空；Web 完整转写直接 GET 已保存文本并导出，没有重新触发 ASR。两类证据分别保留。 |
| 重开、刷新、重启 | 关闭面板重开、刷新后重开、完成报告后的第二次后端重启再打开，均为 COMPLETED，同报告文本、traceId 和完整 counters 相同，原 scope 的模型增量为 0。数据库 context、chunks、结果及摘要也已分别只读检查。Redis 保留，未声称缓存丢失后的冷回源通过。 |
| 失败和恢复 | 默认预算超时明确显示 FAILED，Checkpoint 保留；增加本地运行预算后普通同 scope 提交恢复并完成。没有管理员凭证，不变更角色来制造重放通过证据；管理员重放运行未验证，登记至 S8。 |

完整报告为 11285 个 JavaScript UTF-16 code units、11260 个 Unicode code points；不是两个不同版本。其 UTF-8 SHA-256 为 `756b739462d26c7d576789d75886073539d4c6820d8a93d473644ae512010705`。GENERAL 短片 Critic 通过；完整报告及另外三模式达到轮次上限后带警告完成，符合 PRD R3-07 的允许行为，不代表所有内容判断通过。

## 耗时、计数与资源初值

以下为本机单样本实测，网络、模型生成及缓存状态有影响，不能据此宣称性能改进或容量结论。

| 运行 | 主要阶段与计数 |
| --- | --- |
| 短片 GENERAL 首轮 | trace `33505c03-5dd0-4636-aad6-22eb088d7ff4`；材料 10845 ms，Agent loop 57049 ms；ASR 1、OCR 1、模型 3；报告 3518 字符。 |
| 完整视频首轮，失败 | trace `896112c9-6798-444a-874a-acbe97faacc9`；材料 180602 ms、摘要 12754 ms；Agent loop 120032 ms，预算终止 1；ASR 13、OCR 20、摘要调用 3、模型成功计数 6、模型失败计数 1、Embedding fallback 4。ASR 逻辑分片计数不等于包含重试的 HTTP 次数。 |
| 完整视频恢复，带警告完成 | trace `b0c675b2-8c35-4032-b7ca-9a513269759e`；Agent loop 273359 ms，Executor 130675 ms、Critic 合计 110275 ms；模型 6、两轮 Critic；context 命中 1、chunks 命中 2、Critic 恢复 1、计划修复回退 1，新增 ASR/OCR 均 0。 |
| 另外三模式 | LEARNING loop 189854 ms / 模型 5；REVIEW 186928 ms / 模型 6；CREATION 198967 ms / 模型 6。 |
| 资源采样 | 10:40:26 的应用 JVM working set 456134656 bytes、进程峰值 566042624 bytes、累计 CPU 88.734375 秒。10:40:00 的容器内存：broker 580.7 MiB、MySQL 418.9 MiB、namesrv 345.6 MiB、MinIO 304.6 MiB、Qdrant 94.37 MiB、Redis 9.207 MiB。分别是瞬时采样和进程累计值，不是整次运行的统一峰值。 |

模型用量为当前 telemetry 的估算，未取得供应商账单或精确计费 token。恢复 trace 的输入/输出估算合计 64643，超过本地 50000 阈值仍在最后一轮完成；源码按阶段检查预算，末次调用后的上限并非严格封顶。该既有预算差距登记至分析协调/Agent 的 S6 验证，不倒改配置来声称本轮满足该 token 上限。`vectorStoreWrites` 虽有计数，空向量时 Qdrant 适配器直接返回，不能据此认定实际向量写入。

## 已知缺口与验收限制

| 缺口 | 后续归属 |
| --- | --- |
| 统一媒体有效写回、删除竞态；Redis 完成回执缺持久 uploadId 绑定。 | S1、S2，沿用[对齐记录](s0-alignment.md#缺口归属与后续对齐)。 |
| ASR 按 60 秒格网标记，末段结束写成 780000 ms，超过实际 724565.578 ms；OCR 含噪声。 | S4 精度/材料元数据；本次仅验证播放器按所点时码定位，没有宣称句级或末段精确边界。 |
| 转写枚举音频目录全部普通文件，当前调用均为 UUID 新目录，未观察到污染。 | 保留既有接缝风险，后续修改目录复用时需验证，未为 S0 扩大修复。 |
| 未配置健康 Embedding，来源指纹与发布版本隔离、内容级复用用户核验仍未交付。 | S5、S9；Qdrant 健康与关键词报告通过不等于向量路径通过。 |
| 默认 120 秒不适合本次较慢模型的两轮运行；最后一轮估算用量可超阈值；一次 Replanner 无效计划按既有逻辑回退。 | S6 的协调和 Agent 预算验证；失败和回退证据保留，未改默认或隐藏警告。 |
| SSE 在关闭面板后连接中止产生 IOException / 异常处理日志；Google Fonts 超时、favicon 404。 | 协调/客户端诊断及后续界面阶段；不影响本次主链，不宣称日志零错误。 |
| 管理员重放、分片中断续传与完成回执丢失、真实 MV3 操作、URL 获取隔离、双平台、设计稿及完整 A3。 | 未运行部分明确保留至相应后续阶段，不计作本次通过。 |

## 本地证据与交接

证据根目录为 Git 忽略的 `tmp/s0-preflight/`：`api/`、`api-agent-report.md`、`backend-full-suite.log`、三份 `backend-*.log`、`material-stats.tsv`、`db-after-restart-1.tsv`、`web-full-failed-trace.json`、`web-full-success.json`、导出的 `web-full-report.md` / `web-full-transcript.txt` / `web-full-audio.mp3`、工具元数据及资源采样。登录响应和测试账号文件仅供本地验证，不能加入 Git。

关键截图已实际查看：`web-full-running.png`、`web-full-budget-failed.png`、`web-full-report.png`、`web-full-seek-70.png`、`web-full-refresh.png`、`web-full-transcript.png`、`web-full-backend-restart.png`。保留截图和原始响应用于复核；自动化、浏览器和审查证据分别记录。

规范与需求两轴已审查全部代码 diff 及新增文件；修复了启动器显式空 LLM key 的回退差异，复跑相应检查并实际重启验证。代码修复后连续两轮未发现新的代码问题；最终文档已消除旧状态，另补齐 owner 播放正向 API artifact。19 个交付文件的 UTF-8、真实配置凭证排除及差异空白检查通过，6 份文档的 117 个本地文件链接可解析。阶段完成不自动 commit、push 或进入 S1。

## 2026-11-20 提交前复核

用户明确要求在 S0 已完成且相应测试通过时，于当前分支提交。已复核本阶段范围、原始 API/浏览器/持久化证据与最终代码的对应关系；本次未重发模型请求，沿用仍适用的运行证据。

本轮实际复跑：`server/` 的 `./mvnw.cmd -o -s ../runtime/s0-tools/maven-central-settings.xml -Dmaven.repo.local=../runtime/s0-tools/m2 test`，34 通过、0 失败、0 错误、0 跳过，日志为 `tmp/s0-preflight/s0-commit-backend-test.log`；`client/` 的 `npm test` 为 25 通过，`npm run build` 成功；`extension/` 的 `node --test tests/*.test.js` 为 54 通过；根目录 `./scripts/tests/import-env.test.ps1` 为 6 通过。Compose 样例配置、4 份 PowerShell 文件语法及 `git diff --check` 通过。两轮独立只读代码审查均未发现新的阻断问题。

提交范围为本次 19 个交付文件的 S0 改动。`.gitignore` 中用户原有的 `backend/` 条目留在工作区，不随 S0 提交；真实配置、运行数据、视频、工具、原始证据和历史 worktree 均不纳入提交。S1 的设计讨论另行记录，不代表实施授权或已冻结模块 SPEC。
