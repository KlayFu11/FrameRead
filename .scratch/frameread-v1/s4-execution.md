# S4 固定材料执行记录

日期：2026-11-23，Asia/Shanghai。分支 `wincodex/feat-s4-fixed-materials`，基线 `5061ce9`。范围以 [C-V/C-A 子契约](s4/spec.md)、[Q1～Q7](s4-alignment.md) 和[正式交付计划](delivery-plan.md)为准。

## 模块核对

| 模块 | 已实现内容 | 验证入口 |
| --- | --- | --- |
| C-S 字幕交接 | 同成员枚举、指定单轨获取、受控容器动作、字节与截止预算、私有地址隔离 | `SourceSubtitleServiceTest`、`SourceSubtitleRuntimeTest`、工具测试 |
| C-V 材料构建 | 字幕优先、坏轨整轨拒绝、零重复 ASR、原文/规范化映射、实测分片尾长及帧 PTS、单支容错 | `SubtitleSelectionServiceTest`、`SegmentedTranscriptionServiceTest`、`VideoContextMaterialsTest`、`VideoContextLifecycleTest` |
| C-V 固定与恢复 | 媒体级领取、执行授权、原子采用、MinIO 快照、版本化指纹、缺失/损坏 409、绑定贯穿执行视图 | `FixedMaterialStoreTest`、`FixedMaterialMysqlIntegrationTest`、`VideoContextBindingTest`、`AiFixedMaterialFlowTest` |
| C-M 生命周期 | 活媒体候选采用/放弃、未知 PUT 保留义务、有界清理预算和本地结算入口 | `MediaCleanupServiceTest`、既有 G-M 集成测试 |
| C-A 及来源查询 | admission 贯穿 Dispatch/MQ/Consumer；完成重投、旧消息隔离、争用不计内容失败；关闭旧跨媒体捷径；公开采用事实与鉴权 | `VideoAnalysisConsumerTest`、`AnalysisDispatchServiceTest`、`MediaSourceServiceTest`，实际 HTTP/MQ 运行 |

续做时发现并修复：JSON 尾随垃圾被错误采用、ASR 适配器提前 trim、执行视图及兼容 context 丢绑定、已完成受理重投不匹配、旧受理误重投、帧对象缺失未校验、指纹遗漏成员/原件/语言、空 ASR 被误称采用文本。独立审查还发现字幕工作目录未创建、失权后继续分片/逐帧处理、context 与帧引用未校验、乱序 cue 和帧精度缺口；已补对应回归。坏轨、绑定丢失和 Broker 重投预算有实际失败记录，其他回归以最终运行结果为准，不将未执行的红测称为已运行。

## 验证证据

本地原始日志和测试材料位于忽略目录 `tmp/s4-verification/`，不提交凭据、签名响应或工具原件。

| 检查 | 已观察结果与证据 |
| --- | --- |
| 初次统一聚焦 | 57 项，1 失败、1 跳过；失败为损坏字幕尾部仍被采用，`resume-focused.log`。 |
| 执行视图回归红测 | 5 项中 1 失败、1 错误，均指向固定绑定丢失，`binding-red.log`。 |
| 中间聚焦回归 | 63 项、0 失败/错误、2 跳过；跳过为当次未启用的完整材料流开关，`resume-green.log`，不作为最终全量证据。 |
| 真实材料流 | 真实 MySQL、Redis、MinIO、FFmpeg；字幕/ASR/OCR 为计数替身。2 项通过，覆盖字幕零 ASR、无字幕回退、2375ms 尾片、真实帧对象与重建 Store 实例恢复，包含在最终完整回归中。 |
| 来源工具 | 新镜像中生产脚本，隔离容器内 10 项工具单测通过。镜像 `frameread-source:s4-subtitles-20261123`，ID `sha256:be6f2298b98a39fe748f7b78406945812b4c608e272ab2eed71c6666e847c8fc`。复用现有依赖构建，没有升级工具包。 |
| 出网/进程/资源 | 新镜像 5 组边界回归通过，`boundary-final/evidence.json`；`runtimeSourceOverride=false`，受控监听和故障输入不代表真实平台通过。2/6 GiB 边界沿用稀疏文件及缩小预算方法，不冒充全量物理传输。 |
| 完整后端与打包 | 最终 237 项、零失败/错误/跳过，package 成功，`final-after-review.log`。审查前 228 项不是最终证明。 |
| SQL 扫描范围 | 媒体领取使用 PRIMARY、估计 1 行；当前已清空的固定 Checkpoint 查询为 const 不命中。候选扫描使用 `idx_media_candidate_cleanup` 覆盖范围索引，实际 0 行，EXPLAIN ANALYZE 顶层约 0.414ms；仅为空待清理样本，不作为负载性能结论，`sql-plans.json`。 |
| 实际 HTTP/MQ、重启及删除 | 最终构建运行，恢复及两目标争用完成，两个测试媒体已删除；细节见下文。 |
| 双轴审查及最终自审 | 两轴初审各 4 项已修复；规范轴修复复核完成。契约续审代理触发用量限制，主代理逐项复核，未把失败委派当作通过。最终差异自审随提交收口。 |

## 真实平台样本

生产 `SourceSubtitleService`、`PublicSourceHttp`、`BoundedSourceExecutor` 与字幕采用入口实际运行。未改变 DNS、代理、出网拒绝规则或预算，未读取 cookies，未下载视频。

| 样本 | 实际结果 |
| --- | --- |
| YouTube `9vKqVkMQHKk` | `SOURCE_RESOLUTION_FAILED`。追加一次同镜像诊断证实实际异常为 `ValueError('metadata budget')`，字幕描述超过 1 MiB；不是已证实 DNS 或权限错误。 |
| YouTube `GrNbuWWJYiI` | `SOURCE_RESOLUTION_FAILED`，没有进一步证据支持具体归因。 |
| Bilibili `BV1TJxCzSEEZ` P2 / cid `39527253398` | 请求链路完成，实际返回 0 候选，采用为 NONE；不是成功采用字幕。 |
| YouTube `jNQXAC9IVRw` | 最终目录/有序校验修复后再次通过：2200 个描述，首次即采用人工英文字幕，原件 918 字节、6 个 cue、CUE 精度，耗时 32.897 秒。只枚举和获取单轨，没有下载视频。 |

证据为 `live-subtitles-probe.log`、`live-subtitle-diagnosis-20261123.md` 和 `live-subtitle-final.log`。字幕预算耗尽允许进入 ASR，不通过提高上限使平台样本变成成功。该 YouTube 探针证明真实选轨和原件获取，不单独证明完整报告/追问或真实媒体主链的 ASR 计数。

## 最终 HTTP/MQ 与恢复验收

Windows、JDK 21.0.13、真实 MySQL/Redis/MinIO/RocketMQ/Qdrant，以及本机 FFmpeg/OCR 工具。后端为 `127.0.0.1:9094`，配置入口沿用本地 `.env`；ASR/LLM URL 在本任务实例覆盖为 `127.0.0.1:19094` 的可计数替身，不使用真实模型服务。应用日志为 `api-final-runtime.log`，响应由独立 curl 保存，再用 Python 解析断言。

| 路径 | 预期与实际结果 | 本地证据 |
| --- | --- | --- |
| 上传后实际分析 | 媒体 439 的两个目标由实际 Dispatch→RocketMQ→Consumer→AiService 完成，本媒体材料已固定。首轮模型夹具曾重复启动，其计数不作为最终调用次数证明。 | `api-runtime.log` |
| 删除 context 投影再重启 | 只删除本任务 439 的 MySQL 兼容 context 和 Redis 对应字段，保留固定 manifest/对象；最终构建启动后新目标完成，指纹与快照摘要逐字段相同，ASR 新增 0。 | `api-before-restart.json`、`api-after-restart.json`、`model-counts-restored.json` |
| 同文件副本与目标竞争 | 新媒体 491 独立构建，ASR 替身延迟 60 秒，第二目标实际出现 3 次 `MATERIAL_BUILD_BUSY` 后仍完成；两个目标合计 ASR=1，证明不会因旧 Broker 三次投递上限提前丢失。与 439 的实际内容指纹相同，资源仍各自归属。 | `runtime-evidence.json`、`model-counts-final.json`、`status-completed-copy-*.json` |
| 来源事实和权限 | 归属查询 200 且 FIXED/ASR/FRAGMENT，无私有对象键/完整指纹；重启采用字段相同；其他账号 403、匿名 401。 | `source-fixed-*.json`、`source-foreign.*`、`source-anonymous.*` |
| 删除和清理 | 439/491 均经归属 API 删除，来源 404，Checkpoint 数为 0，清理 DONE；每媒体的视频、帧、固定快照共 3 个 MinIO 对象实际不存在。 | `original-deletion-evidence.json`、`copy-deletion-evidence.json` |

验收账号会话已撤销，验证后端、唯一模型替身和任务来源容器已停止。两个隔离测试账号记录保留在本地验收库，原有中间件保持运行。未使用 Web/MV3 新页面操作，不将本轮接口验收称为客户端交互验收；本轮没有客户端代码变更。

最终恢复和新副本验收前已按命令行核对并终止两个旧夹具进程，只启动一个带 PID 记录的新实例；`model-counts-restored.json`、`model-counts-final.json` 与 `runtime-evidence.json` 均属于该唯一实例。字幕容器夹具已纳入 `scripts/source-runtime/fixtures/`；重建后首次 Java→容器专项出现入口错误，独立保留日志的诊断容器成功，随后原正式期限和断言下复核 1 项通过。首次错误根因未确定，保留 `committed-fixture-test.log`；最终结果为 `committed-fixture-recheck.log`。测试失败目录改为保留，未提高期限、降低断言或放宽网络边界。

## 复现入口与审查

使用 JDK 21，将 FFmpeg/FFprobe 加入 PATH，按既有启动文档启动中间件并加载环境。构建生产来源镜像与字幕[测试夹具](../../scripts/source-runtime/README.md)，运行后端时可启用以下接缝：

| 环境变量 | 覆盖 |
| --- | --- |
| `S1_MYSQL_INTEGRATION=true` | G-M 与固定材料真实 MySQL/MinIO 集成 |
| `S2_MYSQL_INTEGRATION=true`、`S3_MYSQL_INTEGRATION=true` | 既有上传、来源和跨进程恢复回归 |
| `S4_FFMPEG_INTEGRATION=true` | 真实尾片和帧 PTS |
| `S4_FIXED_MATERIAL_FLOW_INTEGRATION=true` | 完整材料流的真实中间件与工具接缝 |
| `SOURCE_RUNTIME_TEST_IMAGE=<生产镜像>` | 受控来源进程与网络回归 |
| `SOURCE_SUBTITLE_FIXTURE_IMAGE=<字幕夹具镜像>` | Java→容器枚举，包括不存在的工作子目录 |

在 `server/` 执行 `./mvnw.cmd test` 或 `./mvnw.cmd package`。真实平台探针和手动 HTTP 证据与夹具测试分开记录。审查报告位于本机 `standards-review.md`、`standards-fix-review.md`、`spec-review.md` 和主代理 `spec-recheck.md`；它们是内部诊断，不作为测试运行替身。

本记录区分本地 G-V 与双平台正例。后续完整报告/追问、同源检索及跨媒体复用仍分别在 S6/S7、S5、S9 验收。当前未宣称完整 A3-09 或 S4 双平台字幕采用通过。

最终 74 个交付文件（含新增源码、测试、夹具及文档）已连续两轮完整自审。第一轮核对选源、授权、原子发布、恢复与回收，以及测试的正常/反例断言；第二轮假设测试可能误通过，复核真实依赖和替身边界、快照/帧归属、计数、SQL 证据和阶段范围，两轮均无新增发现。提交清单、UTF-8、相对链接、凭据标记与证据一致性检查另行通过；用户原有 `.gitignore`、`AGENTS.md` 修改及本地原始材料不纳入提交。
