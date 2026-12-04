# S0 模块职责与实现设计对齐记录

状态：设计对齐已完成，Q1 已确认。本文保留 2026-11-19 的冻结契约、源码接缝和验证设计；后续实施与最新运行结果见 [S0 执行记录](s0-execution.md)。模块 SPEC 的冻结仍以各契约记录为准。

调查日期：2026-11-19。源码基线：`feat/frameread-java`，HEAD `84ef4a475b8a2349f71af6eecc43284f8443b2c1`。本轮只调查与编写对齐文档，不修改业务代码，不 commit。

## 依据与对齐边界

S0 的编号、范围与出口沿用[交付计划 S0](delivery-plan.md#delivery-slices)，模块边界沿用[模块地图](map.md#module-map)。[PRD V3](../../docs/prototype/PRD.v3.md#31-本地视频)、[全局 SPEC](../../docs/prototype/SPEC.md#spec-architecture)、[术语表](../../GLOSSARY.md)和 [ADR 0002～0004](../../docs/adr/)已经决定的内容直接采用。

本轮需要串清的是登录、上传、手动分析、MQ 消费、视频处理、报告、时码与重开在各模块之间怎样交接，以及怎样取得真实基线。S0 不要求先冻结 C-M/C-U/C-V/C-R/C-A 等完整后续契约。源码与冻结契约不一致时记录缺口和所属阶段，不把现有行为改写为目标契约。

## 本轮设计树与确认结论

| 分支 | 当前结论 | 处理方式 |
| --- | --- | --- |
| S0 业务行为、模块职责、数据权威 | 冻结文档已经定义；本轮没有发现必须重新裁决的业务设计分叉。 | 直接引用，不重新提问。 |
| 现有接口、DTO、调用和保存位置 | 已定位，见下文。存在不符合目标契约的实现。 | 记录事实与阶段归属，不以源码覆盖 SPEC。 |
| 首份运行基线的目标 OS | **Q1 已确认：当前 Windows 宿主机**。 | 工具路径、环境装配、启动说明和资源测量以此为基线。 |
| 依赖可用性、样本文件与真实运行结果 | 尚未取得完整证据。 | 后续实施时调查并验证；不要求用户回答可由环境查明的事实。 |

**Q1 · 首份运行基线的目标 OS：已确认。**

用户于 2026-11-19 确认：S0 第一份可复现运行基线采用当前 Windows 宿主机。基线按 Java、Vue、FFmpeg 和 Tesseract 运行在 Windows 宿主机、中间件由 Docker Compose 启动的方式组织；实际进程位置与工具版本在运行验收时核实。工具路径、启动入口和测量条件据此记录；保留现有 Bash 入口，必要时补齐等价的 Windows 启动说明或入口。该决定不代表环境已经可用，也不提前裁决 S3 的下载出网隔离方案。

## S0 模块职责与当前局部实现

以下“冻结职责”是既定设计，“当前接缝”是静态调查结果，两者不是相互替代的完成证据。

| 模块 | S0 使用的冻结职责 | 当前接缝与对齐重点 |
| --- | --- | --- |
| 工程与管理，S0 主责 | 装配运行条件，复现主链，收集检查、故障、耗时和资源证据。 | [dev-up.sh](../../scripts/dev-up.sh)启动中间件并准备 MQ 主题；[CI](../../.github/workflows/ci.yml)给出构建与测试入口；[HealthController](../../server/src/main/java/com/example/server/controller/HealthController.java)只证明进程响应。逐项检查实际设施，不能用 `/health` 代替。 |
| 身份与授权 | 服务端确认用户身份；资源归属取媒体记录。 | [AuthService](../../server/src/main/java/com/example/server/service/AuthService.java)、[AuthInterceptor](../../server/src/main/java/com/example/server/config/AuthInterceptor.java)、[WebConfig](../../server/src/main/java/com/example/server/config/WebConfig.java)提供 Bearer、会话与入口保护。S0 用双账号和过期会话核对实际边界。 |
| 媒体接入与生命周期 | 上传得到已保存媒体，提供所属用户的列表、播放与管理入口。 | [MediaController](../../server/src/main/java/com/example/server/controller/MediaController.java)、[MediaService](../../server/src/main/java/com/example/server/service/MediaService.java)、[ChunkUploadService](../../server/src/main/java/com/example/server/service/ChunkUploadService.java)。Web 当前使用分片链；合并后媒体落库，再写 Redis 完成回执。持久绑定与删除隔离仍有差距。 |
| 固定材料与 VideoContext | 本地视频使用 ASR，与 OCR/关键帧并行，提供分析使用的上下文。 | [AiService.resolveContext](../../server/src/main/java/com/example/server/service/AiService.java)先查本媒体 context，再尝试内容级复用，最后调用 [VideoContextService.build](../../server/src/main/java/com/example/server/service/VideoContextService.java)。目前保存的 context 尚不等于目标契约中的完整固定材料发布。 |
| 长视频与检索 | 消费上下文，提供分块、摘要和可定位证据，允许同源降级。 | [LongVideoContextService](../../server/src/main/java/com/example/server/service/LongVideoContextService.java)、[VideoChunkingService](../../server/src/main/java/com/example/server/service/VideoChunkingService.java)、[VideoEvidenceRetrievalService](../../server/src/main/java/com/example/server/service/VideoEvidenceRetrievalService.java)。当前按上下文末段结束时间是否大于 5 分钟进入长分支；短样本不能证明分块和向量链已执行。 |
| 四模式 Agent | 按目标和实际模式执行 Planner/Executor/Critic，生成结构结果或明确失败。 | [ModeRouter](../../server/src/main/java/com/example/server/service/mode/ModeRouter.java)、[ModeRegistry](../../server/src/main/java/com/example/server/service/mode/ModeRegistry.java)、[AgentLoopService](../../server/src/main/java/com/example/server/service/AgentLoopService.java)。现有循环写入过程与结果 Checkpoint；具体模式贯穿提交和回读。四模式回归结果按实际记录。 |
| 分析应用与异步协调 | 组织提交、消费、上下文与 Agent，拥有作用域状态、报告保存和对外回查。 | [AnalysisController](../../server/src/main/java/com/example/server/controller/AnalysisController.java)、[AnalysisDispatchService](../../server/src/main/java/com/example/server/service/AnalysisDispatchService.java)、[VideoAnalysisConsumer](../../server/src/main/java/com/example/server/consumer/VideoAnalysisConsumer.java)、[AnalysisStatusService](../../server/src/main/java/com/example/server/service/AnalysisStatusService.java)。当前 active/attempts 主要在 Redis，消息尚无目标设计中的持久受理代次。 |
| 持久化与资源适配 | 按业务所有者给出的条件存取媒体、上下文、过程、报告与资源。 | [AgentCheckpointRepository](../../server/src/main/java/com/example/server/repository/AgentCheckpointRepository.java)提供 MySQL 持久保存和 Redis 热读；[AgentCheckpointService](../../server/src/main/java/com/example/server/service/AgentCheckpointService.java)保存 context、chunks 与目标过程。[MinioUtils](../../server/src/main/java/com/example/server/utils/MinioUtils.java)和 [QdrantVectorStore](../../server/src/main/java/com/example/server/service/QdrantVectorStore.java)提供外部资源接缝。 |
| Web 与扩展 | Web 完成上传和手动分析、报告回读及保存媒体定位；客户端只留交互和回查作用域。 | [App.vue](../../client/src/App.vue)、[useAnalysisWorkspace.js](../../client/src/useAnalysisWorkspace.js)、[chunkUpload.js](../../client/src/chunkUpload.js)承接本地旅程；重开先读状态，活动时订阅 SSE。扩展的 [sidepanel.js](../../extension/sidepanel.js)走 URL 导入，不参与本地上传主链，按 S0 登记既有路径现状。 |

来源适配不参与本地上传的取源。它的双平台成员、字幕候选和受控下载设计在 S3/S4 处理，不构成 S0 本地分支的前置。

## 跨模块顺序、数据与失败交接

```mermaid
sequenceDiagram
    participant W as Web
    participant M as 媒体模块
    participant A as 分析协调
    participant Q as RocketMQ
    participant V as VideoContext
    participant G as Agent与检索
    participant D as 持久化与资源
    W->>M: 已登录用户上传并完成媒体保存
    M->>D: 保存视频对象及媒体记录
    M-->>W: 已保存媒体
    W->>A: 用户手动提交 mediaId、goal、actualMode
    A->>Q: 投递分析消息
    Q->>A: 消费者执行分析
    A->>V: 解析已有或构建本地上下文
    V->>D: context Checkpoint及所得帧资源
    V-->>A: VideoContext
    A->>G: 上下文、目标和实际模式
    G->>D: 现有过程与结果Checkpoint
    G-->>A: AnalysisResult
    A->>D: 另写媒体Markdown摘要
    W->>A: 原作用域状态回查或SSE
    A-->>W: 状态和Markdown报告
```

图表达当前正常执行接缝；复用、失败、重试和未来代次保护不能由这条成功路径推定通过。

1. **身份到媒体。** 拦截器确认身份，媒体入口核对归属。前端保存的 userId 或媒体选择不授予权限。S0 必须分别检查媒体列表、播放、分析及成果读取的真实拒绝结果。
2. **上传到分析。** 当前 Web 在分片完成后刷新列表并打开工作区，用户再提交分析。媒体保存成功与分析受理、分析完成分开判断。分析失败不改变媒体已经保存的事实。
3. **提交到 MQ 消费。** 目标按 `String.trim()` 规范化，AUTO 在提交前路由成具体模式。当前 Dispatch 写 Redis active 后发送 MQ，消费者取得锁后进入 `AiService.asyncAnalyze`。S0 记录实际响应、消息消费和持久结果；不据此声称持久受理代次已经实现。
4. **上下文到 Agent/检索。** ASR 当前以 60 秒切片，失败分片跳过；ASR 和 OCR/帧并行，单支失败可使用另一支。S0 核对实际所得文字、帧和时间精度。`targetSource#timestampMs=...` 只是视频时间引用，不能作为真实图片对象的证明。
5. **结果到摘要。** 现有 AgentLoop 保存结果 Checkpoint，AiService 随后写 `MediaFile.aiSummary`。冻结契约要求结果和摘要分写、结果独立可读；当前统一媒体有效条件与代次校验尚未具备。S0 分别观察两份持久结果，不把摘要存在作为目标级报告全部正确的证明。
6. **通知到重开。** `TaskStatus.result` 返回 Markdown。Web 重开恢复该媒体的目标和模式，先查状态，已完成直接显示，活动时订阅 SSE，并调用播放入口。刷新、重开和 SSE 重连都应核对无自动新分析提交、无新增模型调用。SSE 与 Redis Pub/Sub 不承担持久历史回放。

## S0 验证设计与运行输入

以下是后续运行时应执行的设计，不是本轮已执行的测试结果。

| 检查路径 | 样本与操作 | 必须区分的证据 |
| --- | --- | --- |
| 真实主链 | 双账号；新内容的本地视频；登录、完成上传、手动分析、MQ 消费、报告、时码、刷新及重启回读。 | API 与浏览器操作、媒体和目标级 Checkpoint、实际模型调用与 MQ 消费、截图和可核对时码。至少一次成功贯通，不能以缺陷清单替代。 |
| 首次真实构建 | 样本无可复用 context/result；核对 `contextContentReuses` 及 ASR/OCR 的实际执行。 | 当前按 MD5 的内容级复用可能跳过处理。禁止把复用命中当成 ASR/OCR 本次通过，也不为取证清空已有数据。 |
| 长视频接缝 | 按源码判定，使用上下文末段结束时间明确超过 5 分钟的固定样本，记录 chunks Checkpoint 是否命中。 | 分别记录分块、摘要、Embedding、Qdrant 写入/查询是否执行及其结果，记录实际降级路径。短分支通过不能记作长分支通过，长分支进入也不能证明全部外部链路已执行。 |
| 已有回归 | 执行已有后端、Web、扩展检查，登记权限、四模式、分片、导出与失败/重放现状。 | 自动化、真实依赖和浏览器证据分别记录；缺陷按所属阶段登记。 |
| 重开及重启 | 按原媒体、目标、实际模式读取已保存报告。 | 原结果仍可读，模型调用增量为零；不得用新增分析后的结果冒充持久回读。 |
| 初始测量 | 固定代码、配置、样本、OS 与运行条件。 | 端到端及主要阶段耗时、实际可得资源数据、调用计数、已知/未知用量和是否复用。不据一次运行给出性能结论。 |

测试与构建命令沿用[交付计划的既有入口](delivery-plan.md#development-rules)。真实接口与浏览器按 [SPEC §12](../../docs/prototype/SPEC.md#spec-verification)留证。本轮不执行模型联调，也不创建形式化的业务编码 Ticket。

截至本轮，当前 PowerShell PATH 未找到 `java`、`ffmpeg`、`tesseract`；找到 Docker CLI 不能证明 daemon 或中间件健康。根目录 `.env`、`client/node_modules`、`server/target` 不存在，扫描的仓库业务目录中未发现本地视频样本。WSL 枚举返回访问拒绝，不能据此判断发行版是否安装。以上仅描述本会话可观察环境，不表示本机其他位置没有工具或配置。

模型、数据库和中间件配置继续通过[现有配置入口](../../server/src/main/resources/application.properties)及 [.env.example](../../.env.example)提供。对齐记录只保留配置键、配置是否具备和验证结果，不保存凭证值。

## 缺口归属与后续对齐

| 已观察差距或未决项 | 所属阶段与处理 |
| --- | --- |
| 物理删除、缺统一有效写回与最小删除标记。 | S1 / C-M；不能在 S0 宣称删除竞态已解决。 |
| 完成回执只有 Redis，缺持久 `uploadId` 绑定。 | S2 / C-U；保留 S0 分片运行事实与失败场景。 |
| 无平台规范成员、来源说明和受控下载出口。 | S3；不阻塞 S0 本地分支。 |
| 缺完整固定材料、采用元数据、来源指纹及发布边界。 | S4 / C-V；本地 ASR/OCR 基线不等于该契约已交付。 |
| chunks/向量缺来源指纹和已发布派生版本隔离。 | S5 / C-R；记录当前查询和降级事实。 |
| 旧作用域键、结果优先于活动、缺持久受理/执行代次。 | S6 / C-A；[Decision Ticket 01](issues/01-analysis-dispatch-pending-projection.md)保持未决，不在 S0 代填答案。 |
| 追问调用正式结果 Checkpoint 写入路径。 | S7；按 ADR 0002 的既定边界修复，不重新讨论片外补充政策。 |
| 接管、失败台账与管理员重放缺统一持久代次保护。 | S8；保留现有重试与管理回归证据。 |
| 内容级复用未核对同用户及实际指纹，复用帧未复制真实对象。 | S9；属于冻结契约的实现差距，不是新的产品选择。 |
| 扩展只保存 token，关闭侧栏后缺原分析作用域回查。 | 随对应协议阶段处理，S10 做双端合验；S0 不把当前会话 SSE 重连视为侧栏重开通过。 |

发现主链实际阻断后，记录触发路径、预期、实际和影响，确定直接修复范围及所属阶段。主链无法复现时 S0 保持未通过；未运行或失败的子场景不能因本轮静态对齐被标记通过。

## 会话记录

| 轮次 | 调查或决定 | 状态 |
| --- | --- | --- |
| 2026-11-19，准备与首轮 | 核对 PRD、SPEC、ADR、地图、交付计划和实际源码；分别调查分析链、材料/检索链、身份/媒体/客户端；整理本文件。 | 静态调查完成；Q1 的环境决定见下一行。没有新增业务契约裁决，没有业务代码改动，没有运行验收。 |
| 2026-11-19，Q1 回答 | 用户确认 S0 第一份可复现运行基线采用当前 Windows 宿主机，中间件沿用 Docker Compose。 | Q1 已确认；本轮无剩余需要用户裁决的 S0 设计问题。实现和运行证据仍待取得。 |

本轮沿用已冻结的业务行为与模块职责，唯一新增提问 Q1 已得到确认。尚缺的依赖、配置、样本与运行证据由后续实施调查和验证，不视为未决业务设计。后续如实际调查发现新的 S0 关键设计分叉，再按其前置条件提问，不预先展开 S1～S9 的详细设计。
