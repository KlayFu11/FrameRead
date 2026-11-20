# S1 模块职责与实现设计对齐记录

状态：Q1 已确认采用，设计对齐结束。C-M 在 [S1 模块 SPEC](s1/spec.md) 分批冻结；实施与运行状态见 [S1 执行记录](s1-execution.md)。

日期：2026-11-20。分支：`feat/frameread-java`，S1 调查基线为 S0 提交 `085e2eb`。S0 的提交前复核与运行证据见 [S0 执行记录](s0-execution.md#2026-11-20-提交前复核)。本轮仅对齐当前 S1，不重开冻结产品需求。

## 范围与开发流程核查

S1 的范围、参与模块、真实前置和 G-M 出口以[正式交付表](delivery-plan.md#delivery-slices)及[公共契约](delivery-plan.md#delivery-dependencies)为准。依据为 [PRD V3](../../docs/prototype/PRD.v3.md#r3-02-本地上传续传与媒体管理)、[SPEC §6](../../docs/prototype/SPEC.md#spec-data)、[ADR 0004](../../docs/adr/0004-bound-video-task-admission.md)、[模块地图](map.md#module-map)和[术语表](../../GLOSSARY.md)。

- S0 已完成当前 Windows 基线验收。按用户本轮授权复核并在当前分支提交；没有 push，没有集成历史 Python worktree。
- S1 先稳定 C-M 的媒体有效性、归属、写回、删除和资源交接公共面，再确认参与模块的消费方式。不能把流程变成逐个完整设计所有模块后才开始 Ticket。
- S1 当前全部写入口需要接入共同条件；不把完整 S2 上传绑定、S4 材料发布、S5 派生版本或 S6 受理/执行代次提前实施。后续新增入口在所属阶段复用 C-M。
- Decision Ticket 01 仍只阻塞 S6/C-A 的状态面，前端设计和平台下载隔离也不是 S1 的设计前置。相关设施故障只阻止依赖该设施的运行检查。
- 本轮使用 Grill 解决真实未决取舍。确认后才形成模块 SPEC；模块 SPEC、集成说明、Implementation Ticket 与运行验收各自保留明确状态，不互相代替。

## 已冻结的业务与协作约束

以下内容直接采用，不再提问。详细合同以原文为准。

| 已定内容 | 权威依据 |
| --- | --- |
| 所属用户访问和管理媒体，删除不影响其他媒体的有效资源。 | [PRD R3-01 / R3-02](../../docs/prototype/PRD.v3.md#r3-01-身份会话与数据隔离) |
| MySQL 媒体行拥有归属、稳定资源引用与最小删除状态；优先扩展已有表，采用附加 Flyway 迁移。 | [SPEC §6.1](../../docs/prototype/SPEC.md#spec-data) |
| 同一媒体行串行化删除和有效写回；先媒体行后作用域，不同时持有两个媒体写锁。长时间外部调用在锁外。 | [SPEC §6.2](../../docs/prototype/SPEC.md#spec-commit) |
| 采用元数据、Checkpoint、摘要、独立转写和向量发布引用共用媒体有效条件；事务外查到存在不能授权之后的提交。 | [SPEC §6.2](../../docs/prototype/SPEC.md#spec-commit) |
| 删除事务核验归属、使媒体不可读、封止写回、取得本媒体清理引用并移除或失效业务 Checkpoint。 | [SPEC §6.2](../../docs/prototype/SPEC.md#spec-commit) |
| 外部清理在提交后执行，使用可核对的独占资源和有界重试；未知历史归属不猜删，晚到写入不得重新公开。 | [SPEC §6.2](../../docs/prototype/SPEC.md#spec-commit) |
| 已签临时地址有实际撤销限制；删除后停止新签发，不能把数据库删除等同于旧地址立即失效。 | [SPEC §6.2](../../docs/prototype/SPEC.md#spec-commit) |
| 有持久上传完成绑定的墓碑须保留；清理结束且无此绑定的媒体可收缩记录。S2 负责建立完成绑定。 | [SPEC §6.2 / §6.3](../../docs/prototype/SPEC.md#spec-uploads) |
| 结果与摘要分写，摘要失败不抹除已保存结果；媒体已删除的旧执行不得发布成果。 | [SPEC §6.2](../../docs/prototype/SPEC.md#spec-commit) · [ADR 0004](../../docs/adr/0004-bound-video-task-admission.md) |

## 模块局部设计与交接

本节细化冻结职责，尚非模块 SPEC。命名、列、索引、清单编码、扫描和重试数值依据现有工具链确定，不作为无依据的用户选择题。

| 模块 | S1 局部设计与向其他模块提供的交接 |
| --- | --- |
| 媒体接入与生命周期，主责 | 提供有效媒体与归属读取、有效媒体短事务提交条件、删除及资源清单交接。删除在同一事务取得媒体行条件、保存标记与清理依据、失效业务持久记录。对外沿用 `DELETE /media/delete` 的响应结构，成功表示删除事实已提交。 |
| 身份与授权 | 沿用 Bearer 与管理员校验，传递已确认用户身份。媒体归属与存活仍向媒体模块核对，不从缓存、失败台账或 SSE 订阅反推权限。 |
| 持久化与资源适配 | 为业务所有者执行共同提交条件。Checkpoint 各写入口在自身短事务内先锁定有效媒体，再写业务记录；摘要和转写仍分别短事务提交。删除后的清理状态不依赖待删除的业务 Checkpoint。 |
| 分析应用与异步协调 | 普通提交、修订、消费、管理员重放和所有结果/阶段/摘要写回接入媒体有效性。媒体已删时停止有效提交与新步骤；通知、状态及缓存回读也不能绕过。保留现有局部字段更新，完整受理/执行代次由 S6 补齐。 |
| 固定材料与 VideoContext | 资源准备在锁外；发布前在媒体有效事务内确认归属并登记实际资源引用，context 保存服从同一条件。记录本次准备的资源，发布被删除打断时有明确回收责任，不能依赖已删 context 找回全部清单。独立转写只写兼容投影。 |
| 长视频与检索 | chunks 和派生引用按共同媒体条件发布。Qdrant upsert 晚到不构成可读授权，查询仍核对有效媒体；按本媒体清理向量和临时投影。当前只补生命周期条件；实际输入指纹由 S4/C-V 固定，派生版本与同源检索合同由 S5/C-R 完成。 |
| Web 与扩展 | 复用 Web 删除后的列表移除、面板丢弃和流停止。其他已连接 Web/扩展在媒体失效后停止消费成果并按现有失效语义回查；服务端控制发送边界，不仅依靠删除发起页清本地状态。扩展不增加删除功能。 |

推荐将有效性事务接缝放在媒体生命周期与现有 Mapper/Repository 之间，避免通用业务服务相互注入形成循环。公开模块接口表达媒体有效条件与提交结果，各业务模块继续拥有自己的成果语义；不能让资源适配判断报告是否适用。

读取和通知需区分业务授权点与实际网络发送。删除后不再授权新的读取、签发与成果发布；已经返回的数据、在途响应和既有临时地址无法追溯撤回。不得为追求网络层绝对同步而在 SQL 行锁内等待 SSE 或对象网络操作。

## 当前源码接缝与需要覆盖的缺口

以下是 `085e2eb` 的静态事实，不是运行通过记录。

| 接缝 | 观察事实与实施关注点 |
| --- | --- |
| [MediaFile](../../server/src/main/java/com/example/server/entity/MediaFile.java)、[MediaFileMapper](../../server/src/main/java/com/example/server/mapper/MediaFileMapper.java) | 尚无删除状态、清理清单或恢复进度字段，Mapper 只有通用 CRUD。先评估扩展媒体行，不另建清理平台。 |
| [MediaService](../../server/src/main/java/com/example/server/service/MediaService.java) 的 `requireOwnedMedia`、`deleteOwnedMedia` | 当前有效性等同查得到行；直接物理删除后逐项尽力清理。缺少共同事务条件和持久清理依据。列表 generation 已能阻止一类旧查询回填，但缓存失效失败仍需有效性兜底。 |
| [AgentCheckpointRepository](../../server/src/main/java/com/example/server/repository/AgentCheckpointRepository.java) 的 `write`、`writeStandalone`、`writeStage` | upsert 不核对媒体行；读取优先 Redis。必须覆盖所有写入口和缓存命中，不能只给删除方法加事务。 |
| [AiService](../../server/src/main/java/com/example/server/service/AiService.java)、[AgentLoopService](../../server/src/main/java/com/example/server/service/AgentLoopService.java) | 普通、复用与 Agent 路径都会写 context/结果/过程；摘要使用局部字段更新可复用，但当前缺少媒体有效条件。 |
| [VideoAnalysisConsumer](../../server/src/main/java/com/example/server/consumer/VideoAnalysisConsumer.java) | 执行前后检查存在性，中间与异常阶段仍可写回，结束后 purge 不能替代提交时约束。 |
| [TranscriptionTaskService](../../server/src/main/java/com/example/server/service/TranscriptionTaskService.java) | ASR 后按 ID 局部更新，之后写 Redis 并发含文本事件。需覆盖数据库更新和删除之后事件晚到的两个不同窗口。 |
| [TaskEventService](../../server/src/main/java/com/example/server/service/TaskEventService.java) | 建流入口有归属检查，后续 publish/send 没有媒体有效性检查。需覆盖其他页面已连接流和 Redis 投递晚到。 |
| [FailedAnalysisTaskService](../../server/src/main/java/com/example/server/service/FailedAnalysisTaskService.java) 的 `replay` | 现有重放入口未先核对媒体存活，S1 需接入；受理/执行代次由 S6/C-A 提供，完整管理员重放恢复在 S8 验证。 |
| [VideoContextService](../../server/src/main/java/com/example/server/service/VideoContextService.java)、[MinioUtils](../../server/src/main/java/com/example/server/utils/MinioUtils.java) | 视频是 UUID 对象，帧使用全局 `evidence-frames` 前缀，删除依赖 context 中的 URL。新资源建立媒体独占范围；历史资源只使用能证明归属的准确引用，不按全局前缀批量清除。 |
| [QdrantVectorStore](../../server/src/main/java/com/example/server/service/QdrantVectorStore.java) | 有 mediaId 过滤与删除入口，但外部写入和删除竞态不受共同条件约束，当前删除异常仅日志。 |
| [Web 工作区](../../client/src/useAnalysisWorkspace.js)、[App.vue](../../client/src/App.vue)、[扩展](../../extension/sidepanel.js) | Web 删除发起端已有丢弃面板、停止流和防旧列表回填接缝；不能据此推断其他标签页或扩展也得到失效通知。 |

当前跨媒体复用会将帧引用替换为目标视频时码，并非已证明多个媒体共享真实帧。不能编造现存共享资源事故；真实材料复制在 S9 验证，S1 先保证删除只处理可证明归属的资源。

## 设计树与首轮问题

| 分支 | 状态 | 后续处理 |
| --- | --- | --- |
| 删除可见性、共同写回条件、归属和锁顺序 | 冻结 | 直接采用 SPEC。 |
| 现有读取/提交/缓存/SSE/重放调用方 | 已调查 | 以接缝清单约束实施覆盖；不向用户询问代码事实。 |
| 墓碑/清单存储、事务接口、对象引用、测试屏障 | C-M 已冻结 | 已按现有媒体表和调用关系实现，公共面及运行证据见 [C-M](s1/spec.md) 与[执行记录](s1-execution.md)。 |
| 清理跨重启恢复及有界重试耗尽后的运维责任 | **Q1 已确认采用** | 持久清单、分项进度和失败原因；运行或重启后恢复剩余自动预算，耗尽后仅由本地受控运维入口重置清理预算。 |
| 完整上传绑定、固定材料/派生代次、C-A 状态投影 | 后续阶段 | 只消费必要公共面，不在本轮展开。 |

**Q1 · 外部清理失败后的恢复责任。**

确认场景：删除事务已经提交，随后应用崩溃，或 MinIO、Qdrant、Redis 暂时故障。媒体对用户继续失效，但部分对象或投影还未清除。已采用将清理清单、分项进度与失败原因持久保存；应用运行或重启后自动恢复剩余的有界重试；自动预算耗尽后保留记录并明确报错，由部署者通过受控本地运维命令显式重新触发，只重置清理预算。

复用 MySQL 和现有应用进程，模块 SPEC 定义有限次数、退避及批次参数。显式触发不得恢复媒体、修改分析预算或重新投递分析。保留记录使失败可诊断；不新增前台清理页面、独立任务运行时或新的中间件。

[SPEC §6.2](../../docs/prototype/SPEC.md#spec-commit)已确定提交后清理和有界重试，[§12](../../docs/prototype/SPEC.md#spec-verification)将清理频率留给模块 SPEC。用户在本轮明确答复“采用”，以上恢复责任据此冻结；不恢复媒体、不重投分析、不修改分析预算。随后用户授权按约束开发并完成端到端验证。

## 验证设计与退出条件

后续实施先用能复现竞态的回归证明缺口，再验证共同条件。现有 [MediaServiceTest](../../server/src/test/java/com/example/server/service/MediaServiceTest.java)、[AgentCheckpointRepositoryTest](../../server/src/test/java/com/example/server/repository/AgentCheckpointRepositoryTest.java)、[AiServicePersistenceTest](../../server/src/test/java/com/example/server/service/AiServicePersistenceTest.java)、[TranscriptionTaskServiceTest](../../server/src/test/java/com/example/server/service/TranscriptionTaskServiceTest.java)和 [TaskEventServiceTest](../../server/src/test/java/com/example/server/service/TaskEventServiceTest.java)可作接缝，但 mock 调用顺序不足以证明真实事务隔离。

- 使用真实 MySQL 事务屏障交错删除和 Checkpoint、摘要、独立转写提交，检查提交顺序、删除记录和持久结果，不只检查异常。
- 在锁外资源准备、提交前后和清理中注入 MinIO/Qdrant 故障及晚到写入；核对失效不可读、准确清单、可诊断结果和另一媒体仍存活。
- 用真实双账号 API 验证列表/播放/状态/报告/缓存/导出/重放等现存入口，删除后停止新签名，并实测既有一小时预签名在对象清理成功和失败时的限制。
- 浏览器从 Web 实际删除，验证本页、另一已连接页面及扩展的相关回查/流行为；当前 S1 证据须与浏览器替身和真实 MV3 运行分别标注。
- 验证应用中止、重启恢复、依赖恢复、预算耗尽和显式重试，保证清理重试不恢复媒体和分析。

对齐退出条件已满足：Q1 已回答，冻结约束与源码缺口已记录。自动化、运行验收和提交分别在执行记录中登记，不以本文件的设计确认代替实现证据。
