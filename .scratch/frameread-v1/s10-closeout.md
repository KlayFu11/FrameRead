# S10 收尾矩阵与 S11 架构对齐输入

本记录以 `3b7758e` 为审计基线，按[正式交付计划](delivery-plan.md#delivery-slices)、[S10 决定](s10-alignment.md)和[实际执行记录](s10-execution.md)区分已验证、当前待办及旧阶段前置。不改变阶段范围、既有契约或验收门槛；状态须由后续真实结果更新，不能把本矩阵的存在当作通过。

## 优先收尾

| 优先级 / 编号 | 归属与当前事实 | 可执行出口 | 证据及本轮状态 |
| --- | --- | --- | --- |
| P1 / C10-01 | S10 离线评估配套。补齐逐例诊断并修复已复现的来源枚举、原文引证和日期展示问题，原四例最终评分 4/4。 | 原 golden、评分算法与阈值保持不变；四例结构、时间戳、证据/结论支持及关键词均为 1.0。Critic 独立为 3/4，课程例保留片段内时码精度和未知来源措辞警告，不能把机械评分通过当无语义问题。历史 0/4、诊断 1/4、修复中间 3/4 均保留。 | [分批结果与版本哈希](s10/verification/closeout-real-evaluation.json)、[最终课程产物及警告](s10/verification/offline-final-01/01.json)、[执行记录](s10-execution.md#继续收尾的运行证据)。**原评分门槛已通过，警告如实保留。** |
| P2 / C10-02 | S10 Q2/A3-13/A3-20。Web 已从非零播放位置跳回报告时码；本轮 MV3 在实际 YouTube 播放页从 7.552462s 定位至 0.279181s，实际切换其他视频后拒绝导航。 | 同视频与错视频已经实际运行，零业务 POST。Bilibili 同/错 P 仍是明确标注的受控来源与页面夹具；尚无真实分 P 播放器正例，不扩张为双平台实际播放精度通过。 | [实际定位](s10/verification/real-timestamp.json)、[截图](s10/verification/youtube-seek.png)、[既有 MV3 边界](s10/verification/mv3-evidence.json)。**YouTube 实际通过，Bilibili 实际分 P 未验证。** |
| P2 / C10-03 | S10 Q1/Q3/A3-01/A3-16。本轮实际 Web/MV3 各完成切号、实际会话撤销、受控媒体404，共 6 项通过。 | 页面旧正文与接续清除，Web 播放绑定移除，零新分析/路由/导入。删除为 HTTP 边界注入，没有删除已有目标；MV3 用已授权目标线索夹具。活动 SSE 与迟到回调复用自动化，本批未中断真实 worker。 | [六项结果与网络](s10/verification/browser-lifecycle-evidence.json)、[Web 截图](s10/verification/browser-lifecycle-web-account-switch.png)、[MV3 截图](s10/verification/browser-lifecycle-mv3-media-deleted.png)。**已通过所述范围。** |
| C10-04 | S10 Q4/A3-14。Web `1798`、MV3 `1796` 使用同一真实字幕源，原报告复用、零受理模型调用，删 `1795` 后独立资源仍可读；跨账号 `1797` 独立处理，字幕获取失败后合法回退 ASR。 | 对最终修改涉及的链路补必要回归；既有样本、配置与相关代码未变时复用证据。跨账号不能声称采用了相同字幕材料；同字节 ASR 隔离证据另在 `1734`。 | [删源回读](s10/verification/deleted-source-browser-evidence.json)、[字幕/向量与账本](s10-runtime.md#平台与离线评估)。**基线已通过。** |
| C10-05 | S10 配套。续传/完成幂等、独立提取、Markdown/TXT/MP3、追问/反馈/修订、失败管理、健康和重启已运行，真实依赖 API 30 项通过。 | 最终修改若影响该行为，执行对应 API/页面及测试；不因新回复重复所有未受影响检查。记录预期、实际与未验证项。管理入口沿现有权限与 API，不为 S11 擅增管理员页面。 | [API 及持久状态](s10-runtime.md#api持久状态与配套功能)、[Web 记录](s10/verification/web-evidence.json)。**基线已通过。** |
| C10-06 | 最终交付一致性。Ark 适配后完整后端 450 项中 448 项执行通过、2 项条件跳过；未变更的两项来源容器测试复用先前独立通过证据。客户端源码不变，复用 Web 60/build、MV3 84。 | 原始并行实例竞争和配置回归中间失败均保留；最终代码在停止任务实例后完成全量，不改断言。代码、测试、文档及新增证据纳入差异审查，本地提交不 push。 | [原检查及容器补测](s10/verification/closeout-checks.json)、[Ark 最终检查](s10/verification/ark-checks.json)、[详细记录](s10-execution.md#ark-适配最终检查)。**自动化已通过所述范围。** |

## 完整 S10 的旧阶段前置

这里分别登记真实依赖的已补证与未闭合部分，不要求重新开发已完成模块；不能用四例离线 golden 或客户端回归替代。

| 编号 / 旧归属 | 尚缺什么 | 最小补证与边界 |
| --- | --- | --- |
| P10-01 / S4、S7，完整 A3-09 | S4 Bilibili 有效字幕正例仍待补；S7 双平台无上下文/报告复用样本，字幕实际进入报告及追问、同目的 ASR 为零的完整证据未签收。 | 双平台各取可公开获取且有有效字幕的样本，记录选定视频/分 P、实际轨道与原件、采用字段及固定指纹；排除材料/报告复用，核对报告与追问消费同一材料、ASR 计数零及 OCR/关键帧仍处理。平台字幕不可取得不能伪造为成功；已有 YouTube `1795→1796/1798` 是复用场景，不能替代无复用的完整 A3-09。见 [S4 限制](s4-execution.md)、[S7 限制](s7-execution.md#限制)。 |
| P10-02 / S5、G-R | **真实 Embedding 与真实长视频子项已补证。** 用户指定的 Ark 完成协议适配和真实调用。1120 秒实际视频经真实 OCR、DeepSeek 摘要、Ark 2048 维向量及 Qdrant 完成混合检索、报告、追问和实际 Web 时码定位；原快照在重启、重试和查询后不变。 | 本轮是纯 OCR 视觉材料，`textSourceKind=NONE`，19 个 ASR 片段因缺少密钥在 HTTP 前失败。不能替代 P10-01 的 fresh 平台字幕链路；完整 G-R 仍按 S5 原矩阵核对，不新增真实 ASR 门禁。首轮报告触发 50000 Token 预算；显式 120000 Token 验收预算重试后完成，失败证据保留。见 [Ark 真实验收](s10/ark-verification.md)、[脱敏结果](s10/verification/ark-real-retrieval.json)。 |

独立 Linux 实例完整复现、最大文件物理全量/规模压力、最终功能工程验收汇总、性能瓶颈实测与必要对照归 S12，不能为收尾新增系统迁移或无依据优化。按 2026-11-27 用户决定，D1 是全部产品开发和测试完成后的体验优化输入，A3-21 后置独立签收，明确待办及依赖以[正式交付计划](delivery-plan.md#delivery-dependencies)为准。当前业务前置缺口仍留在原归属并链接新证据。

## S11 可以直接消费的边界

S11 是既有业务的 Web 设计适配。页面和组件可重新组织，后端模块所有权、作用域身份和操作副作用继续由现有契约维护。详细字段以模块 SPEC 为权威，下表用于对齐时定位。

| 页面/功能区域 | 已有入口 | 设计适配必须保留的行为 |
| --- | --- | --- |
| 登录与资料库 | `POST /user/register`、`POST /user/login`、`POST /user/logout`；`GET /media/list`、`DELETE /media/delete` | 当前会话、媒体归属和删除边界；列表加载/空/失败；切号及过期清除旧展示。删除不复活目标，其他媒体不受影响。 |
| 本地上传与链接接入 | `POST /media/upload`、`POST /media/init-upload`、`GET /media/upload-status`、`POST /media/upload-chunk`、`POST /media/complete-upload`、`POST /media/upload-url` | 续传凭证及唯一完成；已保存媒体与分析状态分开；导入未知先核对来源/媒体，不自动重复导入。Web 导入后显式启动分析。 |
| 分析工作区与目录 | `POST /analysis/route`、`POST /analysis/ai`、`GET /analysis/analysis-scopes` | AUTO 只用于选择实际模式；持久恢复保存账号/后端隔离的 `mediaId + goal + 实际模式`。主动打开沿目录活动优先，刷新按本标签页原选择回查。目录有分页。 |
| 异步进度 | `GET /analysis/analysis-status`、`GET /analysis/analysis-events` | `NOT_STARTED/QUEUED/PROCESSING/COMPLETED/FAILED` 五公开状态，`stage` 补实际阶段；派发未知为 `DISPATCH_PENDING`，等待接管为 `QUEUED+RETRYING`。`dispatchDeadline/recoveryDeadline` 到期仅 GET 原作用域，`version` 排序，不产生新提交。 |
| 报告、证据与播放器 | `GET /analysis/analysis-status` 返回报告；`GET /media/playback`、`GET /media/source`、`GET /analysis/evidence-search`、`GET /analysis/evidence-frame` | 报告与告警可读，资源受权且绑定目标媒体；关键词/OCR 降级如实显示。Web 定位目标保存视频；扩展只在同视频同 P、可解析时码时跳原平台，保留短链/长分钟及证据精度限制。 |
| 追问、反馈与计划修订 | `POST /analysis/follow-up`、`POST /analysis/agent-feedback`、`GET /analysis/agent-feedback`、`GET /analysis/agent-plan`、`POST /analysis/agent-revise` | 追问与正式报告分离；追问/修订携带所见 `completionId`。普通反馈零分析投递；修订跟随服务端有效作用域，排队保留旧结果，执行开始才按合同重置。扩展不新增这些 Web 专属入口。 |
| 文字与导出 | `POST /analysis/transcribe`、`GET /analysis/transcription-status`、`GET /analysis/transcription-events`、`GET /analysis/download`；Web 本地生成 Markdown/TXT 下载 | 独立文字提取状态与分析状态分开；Markdown 导出仅正式报告，不混追问。MP3 通过后端授权入口读取；Markdown/TXT 从已授权读取的正文生成，失败有可重试提示。 |
| 运维配套 | `GET /admin/failed-analysis`、`POST /admin/failed-analysis/{id}/replay`、`GET /analysis/agent-evaluation`、`GET /analysis/agent-trace`、`GET /health`；离线评估由 `OfflineAgentEvaluationRunner` 启动执行，无独立 HTTP 路由 | 管理权限独立；重放 202 是受理，需继续回查完成。健康只证明进程可响应。保留现有配套入口，不据此扩大普通用户页面范围。 |

上表已按当前 `UserController`、`MediaController`、`AnalysisController`、`MediaProcessingController`、`AdminController`、`HealthController` 的类级与方法级映射核对。帧入口实际是 `GET /analysis/evidence-frame`，来源入口是 `GET /media/source`；参数及响应仍以[全局 API 契约](../../docs/prototype/SPEC.md#spec-api)和对应 Controller 为准。

### 错误与交互状态

- `401` 结束当前会话展示；媒体 `404` 停止目标接续。材料确定缺失 `SOURCE_CONTEXT_UNAVAILABLE` / `SOURCE_MATERIALS_UNAVAILABLE` 与媒体消失不同：已有报告仍可读，依赖材料的操作按 [C-I](s7/spec.md#材料预检)拒绝。
- `ANALYSIS_ACTIVE` 接续已有作用域；`ANALYSIS_DISPATCH_UNKNOWN` 或响应丢失回查原作用域。不能把所有 `409` 都当活动分析，也不能把网络错误当新的提交授权。来源持久化结果不明按 [C-S](s3/spec.md)进入媒体核对。
- `REPORT_CHANGED` 提示刷新所见报告；`FOLLOW_UP_HISTORY_UNSAVED` 保留已生成答案并说明历史未保存；`MATERIAL_CHECK_UNAVAILABLE` 表示暂不可核验。两端共用 [clientErrors.js](../../extension/lib/clientErrors.js)，提示、SSE 和页面生命周期由各端管理。
- S11 页面清单需覆盖正常、空数据、加载、提交中、派发待确认、等待恢复、断线、警告完成、业务失败、权限失效与来源/播放不可用，不能只提供成功结果图。

## 架构对齐就绪判据

1. 当前业务模块和上表入口职责明确，S11 适配范围与 Web/扩展分工没有未裁决变化。新增接口或数据含义须回到拥有者契约处理。
2. C10-01～C10-03 的实际结果和 C10-06 的最终版本证据已登记，未闭合的 P10 前置有明确归属、外部阻塞与复验入口；通过与未通过不混写。若仍有 S10 阻断，不能签收完整 S10，但可以提前进行不依赖该阻断的 S11 架构讨论。
3. 对齐时能逐页说明入口、数据所有者、动作副作用、状态/SSE、权限、错误、恢复及导出/时码精度，不把当前组件代码形态当作必须保留的架构。
4. D1 已按 2026-11-27 用户决定后置到全部产品开发和测试完成后，由用户按体验提供实际文档。业务与接口边界可先确认和交付；A3-21 仍须取得 D1、完成优化后独立留证，不阻塞 S12 功能工程验收。

本轮已具备 S11 业务与模块协作的对齐输入：页面、API、状态、权限与动作边界已逐项定位，新增运行结果如上。P10-02 的真实 Ark 与实际长视频子项已补证；完整 S10 仍未签收，P10-01 的双平台 fresh 字幕链路及真实 Bilibili 分 P 运行证据尚未闭合。S11 的 D1 设计优化按用户最新决定后置；S12 可先进行不依赖未闭合运行场景的架构和实施准备对齐。
