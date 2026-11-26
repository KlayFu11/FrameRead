# S5 同源长视频检索执行记录

日期：2026-11-23～24，Asia/Shanghai。实现分支 `wincodex/feat-s5-same-source-retrieval`，基线 `84f1c57`。范围以[已确认设计](s5-alignment.md)、[C-R/C-M增量](s5/spec.md)及[正式交付计划](delivery-plan.md)为准。实现、自动化测试和本机运行验收已完成；原未配置的真实 Embedding 及真实长视频子项已于 2026-11-27 在 [S10 Ark 补证](s10/ark-verification.md)中验证，原始替身结果保留。

## 实现

- 固定/legacy输入绑定、媒体级派生领取、可确认块阶段恢复、MySQL本地快照与完整向量代次分层发布；未知回执回查、旧代次精确退役、删除和失权隔离。
- 确定性分块及模型输入上限，原cue/ASR区间和点帧不随模型视图截断。查询只读文档派生，精确cue关键词/OCR门槛与有界查询语义匹配分开，概览上下文走明确覆盖通道。
- Embedding及LLM调用遵守剩余deadline和累计预算，Qdrant每次HTTP也受剩余期限约束；未知用量保留，硬预算异常不被降级吞掉。
- 新详细查询兼容旧列表，字幕/ASR/历史来源和实际时间精度可核对；帧通过归属校验和不透明标识读取，不暴露内部对象地址。
- 内部同步[修复命令](../../scripts/retrieval-repair.md)隔离于正常应用装配；既有报告读取不触发修复，丢失远端点集可核对后恢复而不重复已确认模型工作。

## 自动化证据

使用项目JDK21、Maven3.9.12及现有`maven-central-settings.xml`缓存，无依赖升级。PowerShell7加载本地环境，真实依赖开关沿S1～S4并增加`S5_MYSQL_INTEGRATION=true`。本机原始日志、模型替身、随机测试凭据与媒体位于忽略目录`tmp/`，不提交凭据或原始响应。

| 检查 | 实际结果 |
| --- | --- |
| 快照修复红测 | `s5-snapshot-red.log`：1项失败，未实现时有效legacy修复返回null；wrapper/缓存来源错误不是业务红测。 |
| 快照与分析聚焦 | 快照单测 12 项、上下文/检索 4/17 项；覆盖不构建查询、失配、写入未知、阶段复用、丢点修复、账本不可用、提交回执未知、完整性核对异常和缺文本块索引。 |
| 真MySQL/Qdrant | 4项通过：并发目标共享构建、删除交错、同受理重试保留消耗、真实代次退役/丢点重建/删除。模型明确为计数替身。 |
| 完整后端（修复前） | `s5-full-final3.log`：298项，0失败/错误/跳过，package成功；在停止应用后运行，避免共享数据库的 URL 导入清理器干扰 S3 进程恢复计数。应用运行时曾出现 298/1（`s5-full-final2.log`），定位为测试环境隔离，不是 S5 业务断言。 |
| 最终完整回归 | `s5-full-final6.log`：306项，0失败/错误/跳过，BUILD SUCCESS；包含全部审查修复。 |
| 最终 JAR 冒烟 | `58b808d8…` 在独立集合 `s5_runtime_20261123_6fa44b1c45` 上完成媒体 829 的上传、分析、`HYBRID` 6 条命中、帧 200 `mjpeg 320×180` 和 `NOMATCH_` 空结果；文档计数 2 个摘要、6 次 ASR、3 次文档 Embedding，查询未增加。 |
| 审查修复聚焦 | 契约修复 39 项、第二轮 32 项、第三轮 46 项、最终复核 17 项通过；覆盖字幕来源、向量空/禁用降级、完整性核对异常、概览尾部覆盖、缺文本块索引、OCR 关键词与预算结算。 |
| 后续受影响回归 | `s5-final-affected.log`：78项，0失败/错误/跳过，package成功；包括点集修复和查询/帧/模型接口。 |
| 启动装配及点帧精度 | `s5-startup-fix.log`：16项，0失败/错误/跳过，package成功。 |
| 旧报告缺材料兼容 | `s5-final-compatibility.log`：14项通过；当次repackage因运行中JAR占用失败，不冒称打包通过，后续用不可变副本重新验证。 |
| Web | 43项通过，Vite build通过；实际浏览器完成登录、报告检索、空结果、降级和时码跳转，截图见运行表。 |
| 扩展 | 71项既有回归通过；未做真实 MV3 E2E。 |

首次真实持久测试的3处Mockito重设夹具触发null，已改正夹具并保留断言。后续 298/306 项完整回归已覆盖这些场景。Windows自带PowerShell5在现有环境加载器报null array，改用已有PowerShell7；没有升级依赖或修改全局环境加载器。

## 审查和运行发现

首轮双轴独立审查发现并修复：精确检索借块正分混入不相关cue；Qdrant未继承剩余deadline；字幕/legacy来源约束不一致。Standards轴追加发现维护配置被主应用扫描，实际启动也复现Bean冲突；已增加专用维护profile及默认不装配回归。后续复核又发现平台字幕生产值 `SUBTITLE` 与消费值 `PLATFORM_SUBTITLE` 不一致、空点集仍报 `HYBRID`、完整性核对异常触发健康代次退役、超预算概览只覆盖前段、纯画面块阻塞整代索引、失权/追问异常可能被吞、预算结算遗漏及 OCR 关键词无法精确命中；均已修复并补反例。

主代理补查修复未就绪/legacy索引读取、概览尾部覆盖、超长单cue模型视图、远端点集丢失、受权真实帧及活媒体退役回收。禁用Qdrant时不得把已知向量回收义务标DONE，另补handler反例。最终两轮完整差异自审与运行结果在交付前收口。

实际启动早期发生两项环境/调度失败，均保留日志，不作为通过：JVM默认Temp权限问题改用任务目录；主代理并行打包覆盖运行JAR造成文件占用和类加载错误，验证改从按摘要命名的独立JAR副本启动，构建不再触碰运行产物。

## 实际运行与限制

2026-11-23～24，Windows 11，JDK 21，真实 MySQL 8、Redis、MinIO、RocketMQ、Qdrant 1.18.2；LLM/ASR/Embedding 使用本地可计数替身（`127.0.0.1:19095`），不是真实供应方。验证服务 API `9095`、Web `5175`，媒体 593、594、689 均为 306 秒合成夹具（320×180 H.264/AAC，纯色画面加正弦音）。最终 JAR 哈希、进程和集合见 `tmp/s5-verification/processes*.json`、`qdrant-collection.txt`；以下产物均在忽略目录。

| 检查 | 实际结果 |
| --- | --- |
| 上传与分析 | 593/594/689 均完成；文档阶段各产生 2 个 `CHUNK_SUMMARY`、6 次 ASR、3 次文档 Embedding；Qdrant 各 2 个点，payload 含 `mediaId/fingerprint/derivationVersion/generation` 四字段，不同媒体 generation 不同、指纹相同。 |
| 混合检索 | `final-hybrid`、`final-repaired`、`query` 等返回 `HYBRID`、6 条同源 ASR 命中、`precision=FRAGMENT`、`warnings=[]`；命中 `snippet` 含 `S5 fixture spoken words`，帧引用为不透明 64 位摘要。 |
| 无匹配 | `NOMATCH_` 查询返回 `hits=[]`、`warnings=["NO_MATCH"]`；Web 显示“没有找到匹配的视频证据”。 |
| 鉴权 | 匿名检索/帧 401（`code=40100`），另一账号 403（`code=40300`），响应为错误 envelope，不返回图片。 |
| 真实帧 | 授权帧 200 `image/jpeg`，ffprobe 为 mjpeg 320×180；删除媒体后用删除前真实帧摘要请求返回 404（`code=40400`）。 |
| 重启读取 | 多次重启后同一媒体仍 `HYBRID` 并返回 6 条命中，文档阶段计数不增加；最终 JAR 上的查询与帧通过。 |
| 降级 | Embedding 注入 500 → `LOCAL_KEYWORD` + `EMBEDDING_UNAVAILABLE`；停止 Qdrant 容器 → `LOCAL_KEYWORD` + `VECTOR_UNAVAILABLE`；两种情况下仍返回 6 条同源命中。注入与恢复各保留独立 `final-embedding-*` 产物。 |
| 点集缺失 | 删除 Qdrant 全部点后，修复前行为曾错误返回 `HYBRID`；修复后 `final-points-loss` 返回 `LOCAL_KEYWORD` + `VECTOR_UNAVAILABLE`，不再宣称已就绪。 |
| 维护修复 | 点集 0→2：`retrieval_repair mediaId=689 localReady=true vectorReady=true status=VECTOR_READY`；无模型请求，复用已确认摘要；再次维护幂等，报告结果 SHA-256 前后均为 `65693d…`，未改固定采用事实或报告。 |
| 默认列表兼容 | `details=false` 返回 `Result.data` 数组（6 条），`details=true` 返回 hits/mode/warnings 对象。 |
| 删除与回收 | `DELETE /media/delete` 200；删除后检索/真实帧 404、列表不含媒体；Qdrant 0 点、MinIO 对象在等待窗口内清空、`media_files.cleanup_status=DONE`、`agent_checkpoints` 无行、Redis 无该媒体键。 |
| Web 交互 | 真实页面登录、打开报告、混合检索、空结果与降级状态均可见；点击 02:00 证据后播放器 `currentTime≈131s`、`paused=false`、无媒体错误。截图 `s5-web-nomatch.png`、`s5-web-seek.png`、`s5-evidence-hybrid.png`、`s5-evidence-degraded.png`。 |
| 查询只读 | 查询阶段仅有 `RETRIEVAL_PLANNER`/query Embedding/`RETRIEVAL_MATCH`，无 `CHUNK_SUMMARY`、ASR 或文档向量重建；代码路径只读快照或本地分区。 |
| 前端与扩展 | Web 43 项测试与 Vite build 通过；扩展 71 项既有回归通过，未操作真实 MV3 页面。 |

审查和本机运行修复的问题：

- 平台字幕 C-V 生产值为 `SUBTITLE`，S5 消费面只认 `PLATFORM_SUBTITLE`，导致字幕被标为历史未知且正确标签被校验拒绝；在 `VideoContext.MaterialBinding` 边界统一归一化，并用真实 `SUBTITLE` 值贯通检索与证据校验测试。
- 向量关闭或 Qdrant 可达但点集为空时曾仍报 `HYBRID`；现统一降级并带 `VECTOR_UNAVAILABLE`。
- Qdrant 完整性核对异常曾触发重建并退役健康代次；现保留已发布事实，只让本次结果降级。
- 失权/协调异常曾可能在提交回查和 Agent 追问工具中被吞掉；现在先传播终态异常。
- 超预算概览曾只保留时间轴前段；现按时间轴等步长抽样并尽量保留尾部。后续复核修正了步长方向：取满足预算的最小步长，保留更多采样点。
- 工具调用空响应未结算用量、线程池拒绝被误记为成本未知；现分别按未知用量和已知零用量结算。
- 纯画面 chunk 的空向量曾阻止整代向量写入；现只索引有文本的 chunk，其他 chunk 保留在本地快照。
- 模型空响应/线程池拒绝曾遗留未结算用量；写前失败曾遗留永久未结算候选；均已结算为未知或已知未写。
- 纯 OCR 命中曾因 `visualKeywords` 为空而无法成为精确匹配；现关键词命中 OCR 也成立。
- 维护进程 `ObjectMapper` 缺少 Java Time 模块，首次维护出现遥测序列化告警；已注册模块并加序列化回归。

限制：

- 本阶段原验收使用 3 维 Embedding 替身和合成 5 分钟纯色视频。2026-11-27 已以用户配置的 Ark 补真实 2048 维向量、1120 秒视频 OCR、混合查询、报告、追问及实际帧定位，见 [Ark 真实补证](s10/ark-verification.md)。完整 G-R 保持原矩阵口径，不新增真实 ASR 前置，也不将部分补证写成整套矩阵重跑。
- S5 原始验收未实际运行平台字幕、OCR 与语义同义通道；后续 S10 已补实际 OCR 和同义查询。S4 的 Bilibili 有效字幕正例及 S7 完整 A3-09 仍待补。
- 扩展未连接真实后端做 E2E；S6/S7/S9 范围不变。
- 未采集 SQL EXPLAIN/扫描范围等性能证据；删除 MinIO 清理在脚本 60 秒等待窗口内完成，未测更长延迟。
- 验收账号昵称为脚本本地编码造成的乱码，不影响检索与鉴权；截图与响应产物保留在 `tmp/s5-verification/`。
