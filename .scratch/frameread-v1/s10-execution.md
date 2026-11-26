# S10 双端业务合验执行记录

2026-11-26，分支 `wincodex/docs-s10-dual-client-alignment`，实施基线 `6c9ed33`。范围及已确认接缝见[对齐记录](s10-alignment.md)，阶段与运行前置见[正式交付计划](delivery-plan.md)。业务实现、自动化与本机双端功能检查已完成；用户授权后的真实模型四场景评估已执行但质量 0/4，完整 S10 仍未签收。

## 实施计划与完成标准

1. 补齐 Web 本标签页的已选实际作用域恢复，以及扩展按可信账号和后端隔离的报告回查；刷新与重开不能新增导入、AUTO 路由或分析提交。
2. 扩展从目标媒体来源恢复时码定位，错误来源、错 P 或不可确认时保留报告并禁用定位。共享稳定错误到客户端操作的映射。
3. 对已确认的作用域、来源和错误接缝执行行为回归；运行 Web/扩展全量测试、Web 构建和后端回归。
4. 实际 Web 与 MV3 操作验收、真实后端配套 API 回归及 S9 同用户复用/跨用户隔离/删源重开。记录接口、网络、截图、调用账本与证据限制。
5. 全差异自审连续两轮无新问题，独立 Standards/Spec 审查，修复复测后本地提交。不 push。

真实平台字幕、向量和真实供应方证据需分别标明。工具或外部依赖阻塞不能记为验收通过；仅阻塞其依赖检查。

## 会话记录

- 已核实目标 worktree 与基线。开始时存在用户提供的 `delivery-plan.md` 修改和未跟踪 `s10-alignment.md`，作为实施输入保留。主工作区与其他 worktree 不修改。
- Web、扩展实现与后端运行准备按路径分工并行；主代理负责共享错误映射、浏览器验收、集成和最终审查。
- 后续由主代理接手中断的客户端实现，独立完成集成、回归及实际浏览器验收；后端验收另由执行代理完成，见[真实依赖记录](s10-runtime.md)。

## 业务实现

- Web 使用 `sessionStorage` 保存本标签页的账号、后端和已选媒体/目标/实际模式。刷新优先回读该作用域，主动打开媒体仍沿用目录活动优先；目录故障不覆盖原线索。关闭、退出、过期和媒体失效清除对应展示及线索。
- 扩展的已保存线索提供原分析回查和分页目录选择；没有作用域的已保存媒体可以由用户显式启动分析，不必再次导入。AUTO 确认后、外发提交前一次保存目标和实际模式，避免重开时出现混合身份。
- 扩展首次完成、候选确认和重开均读取目标 `/media/source`；按后端平台身份、视频 ID 和明确分 P 检查当前标签页。来源暂不可用时保留报告并禁用定位，删除或失去授权时停止接续。账号变化后的迟到存储清理和请求不再覆盖登录页。
- 两端共用 `extension/lib/clientErrors.js`：来源结果不明核对媒体，分析结果未知只回查原作用域，只有活动冲突才接续。保留无 reason 的旧普通 409 兼容；修订不套用此兼容。未新增后端接口、数据表或扩展追问/修订功能。

## 自动化与审查

| 检查 | 结果 |
| --- | --- |
| Web `npm test` | 60 项通过，0 失败。覆盖指定作用域恢复、目录故障、纯文本 502 回查、迟到响应、材料缺失和既有交互。 |
| Web `npm run build` | 生产构建成功；项目使用 JavaScript/Vue，没有独立 typecheck 入口。 |
| 扩展 `node --test` | 84 项通过，0 失败。覆盖共享错误动作、只读重开、来源失效、分页、显式提交、AUTO 原子线索及账号切换竞争。 |
| 后端全量及容器补测 | 440 项全部执行通过；全量先通过 438 项，另外 2 项在启用实际来源镜像后单独补测。Jar 打包成功，见[构建与 API 记录](s10-runtime.md)。 |
| 差异检查 | `git diff --check` 通过；未将本地凭据、环境文件、运行日志或浏览器 profile 加入提交。 |

独立 Standards/Spec 审查发现并修复了迟到作用域污染、重复消费非 JSON 错误响应、账号单字段变化异常、目录分页缺失、来源故障阻断报告、已保存媒体无法显式启动、AUTO 线索混合及删除清理竞争。每次修复补充回归并重新完整审查；第 4、5 轮完整审查连续未发现新增或未解决问题。主代理复核全部源码、测试、新增文件及证据，确认最终通过结果与当前改动一致；未发现新的未解决问题。

## 实际 Web 与 MV3

环境为 Windows、Chromium 156、本任务独立后端 `127.0.0.1:9110` 与 Vite `127.0.0.1:4310`。MySQL、Redis、MinIO、RocketMQ、Qdrant 和来源容器为真实依赖；LLM、ASR、Embedding 使用回环计数替身。扩展为实际 unpacked MV3，启用实际 service worker、Chrome storage 和 tabs API；侧栏文档在扩展标签页中交互。验收副本只将后端地址和 `host_permissions` 改为独立端口，后端配置精确扩展 origin。

| 场景 | 预期与实际 |
| --- | --- |
| Web 指定作用域刷新 | 在媒体 `1733` 两个普通作用域间选择第二个，刷新恢复 `GENERAL:S10 alternate selected scope acceptance`；网络仅 GET，无重新路由、导入或分析提交。 |
| Web 目标播放器 | 通过原生播放控件先播放到非零位置，再点击真实报告 `[00:00]`，实际 `currentTime` 回到 0 附近。不是用初始 0 位置证明跳转。 |
| 阅读、追问及导出 | 实际填写追问并收到独立回答，正式报告不变，Markdown 不含追问；点击反馈、MP3 和独立转写/TXT 导出成功。检查桌面及 390×844 页面。 |
| MV3 既有媒体回查 | 用已获授权的实际媒体建立本地线索夹具，重开直接回查 `1733` 的原目标和实际模式，零业务 POST；目录选择同样只读。来源 503 时真实报告仍可读、时码禁用。 |
| MV3 时码边界 | 来源元数据和平台页面使用明确标注的受控夹具，实际 tabs API 将同视频 P2 加上报告时码；P1 拒绝导航。来源未知不提供可用跳转，未把此场景称为真实 Bilibili 播放精度验证。 |
| SSE 与期限 | 受控注入 `QUEUED/RETRYING` 和恢复期限，并断开 SSE；期限到达后 GET 实际同一目标状态，最终恢复真实报告，业务 POST 为零。 |
| MV3 真实平台主链 | 实际导入 YouTube `jNQXAC9IVRw`，目标 `1796`；AUTO 实际为 GENERAL，经真实 SSE 完成。关闭再开回查同媒体/目标/GENERAL，不重新导入、路由或提交。 |
| Web 真实平台及丢失响应 | 同 URL 导入目标 `1798` 后没有自动分析。用户点击开始后后端实际返回 202，验收故意丢弃响应；客户端 GET 原作用域并完成，分析 POST 总数为 1。再次刷新 POST 为零。 |
| S9 双端同组复用 | `1795` 为平台源，MV3 `1796` 和 Web `1798` 均实际采用英语人工字幕、报告复用且原受理模型账本为零；真实向量及帧对比见[后端记录](s10-runtime.md)。跨账号媒体另行本地处理。 |
| 删源后双端重开 | 删除源 `1795` 后，Web 实际重开 `1798`、MV3 重开 `1796` 的原作用域，报告保持可读，两个客户端业务 POST 均为零；后端核对完成身份和帧字节不变。 |

已实际查看关键截图，没有发现遮挡、溢出或交互控件不可达。报告中的 Critic 警告按原文显示，不把替身结果视为真实内容质量证据。扩展仍保留未展开 `b23.tv` 无法确认身份、部分超过两位分钟的 `[123:45]` 不生成定位按钮的既有限制；Web 支持长分钟时码，扩展可以使用可解析的 `h:mm:ss`。

### 留存证据

- [Web 网络与结果](s10/verification/web-evidence.json)、[Web 真实平台及响应丢失](s10/verification/web-platform-evidence.json)。
- [MV3 边界与 SSE 回查](s10/verification/mv3-evidence.json)、[MV3 真实平台](s10/verification/mv3-platform-evidence.json)。
- [删源后的双端网络记录](s10/verification/deleted-source-browser-evidence.json)、[Web 报告截图](s10/verification/web-deleted-source-target-report.png)、[MV3 报告截图](s10/verification/mv3-deleted-source-target-report.png)、[Web 窄视口](s10/verification/web-report-mobile.png)。

可复现的本地脚本在忽略目录 `tmp/s10-verification/`：`browser-web.cjs`、`browser-mv3.cjs`、`browser-platform.cjs`、`browser-web-platform.cjs`、`browser-reopen-platform.cjs`。使用已安装 Playwright 与独立 Chromium，由页面操作推进；账号仅在该目录下的本地配置中，日志不含凭据。运行后浏览器上下文均关闭。

## 3b7758e 基线限制

- 离线评估入口的计数替身结果为 4/4 结构有效、质量 0/4。用户明确授权后另执行一批真实 `api.deepseek.com / deepseek-flash` 四场景，结构、时间戳和关键词覆盖全部达标，但结论证据支持率为 0、0、0.4、0，质量通过仍为 0/4；详见[实测记录](s10-runtime.md#平台与离线评估)与[脱敏结果](s10/verification/offline-real-result.json)。模型产物未完整留存，准确失败根因尚未确定。
- 原外发授权阻塞已经消除；当前未通过项是实测质量，而非等待授权。没有更换模型、调整 golden/评分阈值或重复评估来提高通过率。独立 `9111` 评估实例已停止，已有自动化与双端证据仍适用于未改变的业务代码。
- 本轮补齐 YouTube 真实字幕与同组复用，没有重新签收全部双平台字幕候选、真实 ASR/LLM 供应方质量、独立 Linux 部署或 S11 的设计文件验收。既有阶段证据按[正式计划](delivery-plan.md)分别保留；不据此宣称完整 V1 已验收。

## 基于 3b7758e 的继续收尾

用户明确要求继续完成 S10 范围内开发与测试，达到开始 S11 架构对齐的条件。目标 worktree 和分支保持不变，开始时 HEAD 为 `3b7758e`、工作区干净；其他 worktree 保留。

当前按以下出口推进，完成后登记实际证据和版本：

1. 为现有离线评估补齐可选的逐场产物与证据诊断，先获得真实失败反例，再修复已证实的问题；保留原四场景、评分阈值和来源约束。复验统一调度，避免多代理重复调用。
2. 补齐 S10 双端真实平台时码和账号/会话/删除交互证据，复用仍适用的既有检查。
3. 按正式计划核对 S10 前置的旧阶段未签收项，明确实际可补验范围及外部限制，不通过改写依赖宣称完成。
4. 形成可供 S11 对齐的页面职责、模块/API/SSE、权限与生命周期、错误与证据定位契约清单。D1 缺失与 S11 可并行对齐的边界按正式计划保留。
5. 完成相应回归、实际应用验证和连续两轮差异审查，更新交付计划并本地提交，不 push。

当前收尾矩阵与 S11 页面/API/状态交接见 [s10-closeout.md](s10-closeout.md)。基线结果保留，不覆盖历史批次；以下是本轮新增证据。

### 继续收尾的运行证据

- 实际 Web 与解包 MV3 各完成切号、实际 `/user/logout` 撤销会话、受控 HTTP404 三项操作，共 6 项通过。旧正文、Web 播放绑定与标签页选择清除，没有新增导入、AUTO 路由或分析 POST。MV3 恢复线索使用已有授权目标夹具；删除场景仅注入边界响应，没有删除目标媒体。活动 SSE 的迟到回调仍由既有自动化覆盖，本次未取消真实运行中的 worker。
- [双端生命周期结果](s10/verification/browser-lifecycle-evidence.json)保留请求方法与路径、注入位置、控制台错误及限制；截图示例：[Web 切号](s10/verification/browser-lifecycle-web-account-switch.png)、[MV3 删除](s10/verification/browser-lifecycle-mv3-media-deleted.png)。浏览器上下文已关闭。
- 扩展在真实 YouTube `jNQXAC9IVRw` 页面实际播放至 `7.552462s` 后点击报告 `00:00`，播放器解码位置为 `0.279181s`、URL 带 `t=0s`；切换到实际其他视频后同按钮拒绝导航。网络仅读取 `/media/source` 与原报告，零业务 POST。见[实际定位数据](s10/verification/real-timestamp.json)、[截图](s10/verification/youtube-seek.png)。这是同视频定位与错视频拒绝证据，不代表逐帧精度，也不替代真实 Bilibili 分 P 验收。
- 真实模型诊断确认 Critic 曾建议将合法来源枚举改为字段名或 URL，Executor 将字段路径与元数据混入 `evidence.content`。修复为分析角色共享且不可由 Plan/Critic 改写的证据协议；路由、检索、摘要与追问不携带这段报告协议，遥测按实际提示计量。诊断目录默认关闭，显式启用才保存实际产物，已有结果拒绝覆盖；异常日志与 JSON 不保存供应方异常正文。
- 第一批带诊断的真实结果为 1/4，修复来源/引文协议后为 3/4；后一批四例证据、结论支持和 Critic 均通过，剩余冲突例因“八月一日”与原关键词“8月1日”的字面差异未过原门槛。保留[诊断批次](s10/verification/offline-diagnostic-01/01.json)与[协议修复批次](s10/verification/offline-corrected-01/04.json)，不改 golden、评分算法或阈值；进一步统一结论日期展示，证据仍逐字保留原文。

旧阶段前置仍在收尾矩阵单列，未用页面或 golden 检查代替。2026-11-27 已补真实 Ark 和实际长视频纯 OCR 检索、报告、追问及播放器定位，详细事实、首轮预算失败及重试边界见 [Ark 补证](s10/ark-verification.md)。完整双平台 fresh 字幕及真实 Bilibili 分 P 证据仍未闭合。S11 架构对齐可消费当前交接；完整 S10 未签收。

最终原四场景于 22:34:25～22:37:04（Asia/Shanghai）完成，原评分门槛 **4/4 通过**：结构有效，时码覆盖、证据支持、结论证据支持和关键词覆盖均为 1.0。Critic 为 **3/4**；课程例仍指出 125000/130000ms 虽在片段内，但缺少逐词定位依据，以及“不是 ASR”不能由未知绑定推出。原评分只检查片段覆盖和文本绑定，不能声称所有语义警告消除。没有改 golden、判据、算法或阈值，也没有改写模型输出再评分。完整[最终产物](s10/verification/offline-final-01/01.json)与[各批摘要、源码及输入 SHA-256](s10/verification/closeout-real-evaluation.json)已留存。独立评估实例已停止。

### 最终代码检查

最终审查修复了失败异常正文进入日志及报告协议影响无关角色两项问题；新增回归覆盖日志/JSON 哨兵、五个分析角色的实际 HTTP 提示以及检索角色不携带报告协议。审查后完整后端 `package`：443 项中 441 项执行通过，2 项因容器条件跳过；以现有容器镜像单独启用这两项后均通过，合计 443 项通过。Web 60/build、MV3 84 的基线检查在本轮客户端源码未变化的前提下复用。

全量第一次与两个任务验收实例同时运行，真实数据库测试出现固定材料执行为空、资源清理仍待处理和清理次数竞争共三项失败。停止本任务实例的定时扫描后隔离全量无失败；审查修复后的最终版本再次完整运行也无失败。未改断言或跳过失败项。失败日志留在 `tmp/s10-closeout/backend-full-with-running-services.log`，最终命令、数量与日志 SHA-256 收入 `s10/verification/closeout-checks.json`。

后端运行命令沿既有本地 `tmp/s10-verification/runtime/build-backend.ps1`、`source-runtime-tests.ps1`；前者从忽略配置装载真实依赖并启用项目既有集成开关，后者启用 `BoundedSourceRuntimeTest`、`SourceSubtitleRuntimeTest` 的现有镜像。真实模型使用独立不再覆盖的 Jar，避免正在运行的 Spring Boot Jar 被打包覆盖。诊断可通过 `--agent.evaluation.enabled=true --agent.evaluation.output-directory=<新的本地目录>` 启用，目录不能包含 `01.json`～`04.json`，不配置输出目录时不落盘。

已完整审查本次代码、测试、文档与新增证据；修复审查发现后重新开始计数，连续两轮未发现新问题。独立复核还验证四个最终输入与 golden 相同、实际证据检查及摘要哈希一致，六个生命周期结果和时码结果与留存文件一致；交付文本凭据扫描通过。本次不修改客户端源码、不改评分或来源验证器、不 push。

### Ark 适配最终检查

2026-11-27 完成 [Ark 真实长视频补证](s10/ark-verification.md)。`EmbeddingUtils` 增加明确协议选择，保留默认 OpenAI、旧索引身份与构造入口；Ark 请求/响应和凭据回退隔离分别由协议及 Spring 配置回归验证。真实使用仅发送文本给多模态 Embedding 接口，不宣称向量模型已消费视频画面。

中间完整检查曾有 4 项失败：3 项因宿主真实环境污染配置缺项测试，1 项因旧测试仍要求 Environment 直接展开 fallback。现测试移除宿主 `systemEnvironment`，并以实际适配器兼容身份及原有 HTTP Authorization/path/vector 断言验证 fallback；没有删业务断言或跳过用例。修复后 focused 19/19、完整 `package` 450 项中 448 项执行通过，2 项来源容器条件跳过，BUILD SUCCESS。两项未修改的容器测试沿用[先前独立通过证据](s10/verification/closeout-checks.json)，不宣称本次全量执行了它们。客户端未改，复用 Web 60/build、MV3 84。

最终检查使用同一 `build-backend.ps1`，开始前停止本任务后端，结束时间 00:49:34（Asia/Shanghai），耗时 5:27。源码及日志哈希见 [Ark 检查记录](s10/verification/ark-checks.json)。真实报告曾以默认 50000 Token 预算终止，显式 120000 Token 验收预算重试后完成；此运行配置没有改动产品默认预算。完整双平台 fresh 字幕及 Bilibili 分 P 仍未签收，S11 仅具备架构对齐输入。
