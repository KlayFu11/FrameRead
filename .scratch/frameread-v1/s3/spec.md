# C-S 1.0：单视频来源与安全导入

Status: frozen，2026-11-22。用户已确认 [Q1～Q8 与整体设计](../s3-alignment.md)，并授权固化后实施。冻结表示当前切片可消费的契约已确定，不代表 E1 或 S3 验收通过。

权威范围：[PRD R3-03](../../../docs/prototype/PRD.v3.md#r3-03-单视频链接与来源识别)、[全局 SPEC §5、§6、§8](../../../docs/prototype/SPEC.md#spec-source)、[模块地图](../map.md)、[ADR 0006](../../../docs/adr/0006-persist-url-import-preparation.md)。阶段、真实依赖及 G-S 以[交付计划](../delivery-plan.md#delivery-slices)为准；复用 [C-M 1.0](../s1/spec.md)，不修改 C-U 语义。

## 2026-11-27 字幕登录态增量 C-S 1.2

用户已明确授权新增可选本地 Bilibili 登录态配置。`BILIBILI_COOKIE_FILE` 指向有限大小的 UTF-8 单行 Cookie header 值文件，不包含 `Cookie:` 前缀；未配置保持匿名。文件值不进入公开响应、日志、异常、材料指纹或可提交配置。缺文件、格式错误等使用不含凭据的稳定诊断，字幕失败后的材料回退继续归 C-V。

凭据仅用于已确认 `SourceIdentity` 的 `https://api.bilibili.com/x/player/wbi/v2` 初始字幕元数据请求，端口只允许默认 HTTPS 或 443；通用 `SourceHttp.get` 保持匿名。所有请求仍执行原 DNS 固定、逐跳网络政策和期限/体积限制，任何重定向都不再携带 Cookie。view 身份核对、字幕原件 CDN、其他来源及受限下载容器不接收凭据；本增量不增加公开 API、私有视频导入、浏览器凭据自动导出或第二套业务状态/恢复判断。

## 1. 职责、接口与交接

媒体拥有导入准备记录、用户/宿主名额、发布和回收；来源适配拥有成员确认及本次下载描述；工程拥有实际连接、进程树与目录边界。来源不得启动分析、写 Checkpoint 或采用文本材料。S4 另行冻结字幕/ASR、有效输入指纹及材料，不把导入来源 SHA-256 当作有效输入指纹。

公共 HTTP：

| 接口 | 成功与失败 |
| --- | --- |
| `POST /media/upload-url?url=...` | 继续同步返回原 `MediaSummary`。仅新建一个已保存媒体，不新增公开操作 ID。错误除既有 code/message 外含 `data.reason/stage`。 |
| `GET /media/source?id=...` | 先按 C-M 验证当前账号归属及未删除，再返回单媒体 `MediaSourceSummary`。列表保持原结构，不批量返回来源。 |

来源到媒体的 Java 交接在 `service.source`：`SourceService.resolve(String, Path, Instant)` 返回 `ResolvedSource`；`download(ResolvedSource, Path, Instant)` 返回 `DownloadedSource`，后者的 `identity()` 与 `file()` 是媒体发布依据。两次调用消费同一来源绝对截止；媒体在其外设置总截止。`SourceIdentity` 字段为 `sourceType, canonicalUrl, platform, videoId, part, memberId, title, durationSeconds, inputDisplay, inputRedacted`，只含安全、可持久身份；临时下载 URL 和工具材料仅在 `ResolvedSource` 及本次任务目录中使用。后续可沿规范身份重新解析并核对同一成员，不能依赖过期下载 URL。

`SourceIdentity` 类型为 `BILIBILI / YOUTUBE / GENERIC`。已确认的本地新媒体为 `LOCAL`，旧行保持 `LEGACY_UNKNOWN`，不从文件名、MD5 或旧报告补造平台信息。Bilibili 必须由 Java 确认 BVID、P、cid 或等价成员；YouTube 确认 videoId；下载元数据须独立比对成员，缺证据或错成员不得发布。通用输入只陈述可证实信息。

安全来源 JSON 不超过 16KiB。inputDisplay/canonicalUrl 各不超过 2048 字符，title 512，videoId/memberId 128，platform 32；时长有限非负，P 为正整数。普通安全公开输入可展示可核对 URL；签名、凭据和敏感 query 删除且 `inputRedacted=true`，通用输入无法证明路径安全时仅展示主机。公开响应不返回 SHA-256、MD5、对象键、内部准备 ID、原始工具日志或下载材料。

`MediaSourceSummary` 字段：`mediaId, sourceType, inputDisplay, inputRedacted, canonicalUrl, platform, videoId, part, memberId, title, durationSeconds, adoptionState, textSourceKind, language, subtitleType, timePrecision, diagnostic`。S3 新媒体采用状态为 `UNFIXED`，textSourceKind 等尚未知字段为空；旧数据为 `LEGACY_UNKNOWN`。本切片不声称旧 context 已完成 S4 固定。S4 后续在此公开契约扩充固定材料的真实投影。

## 2. 状态、数据与原子发布

扩展 `media_files` 保存 `source_type`、安全 `source_identity` 和 `source_sha256`；本地写入明确类型。旧行默认 LEGACY_UNKNOWN，删除墓碑清空新增 payload。MD5 兼容行为保留。来源读取不扩大其他账号、删除媒体或对象访问权限。

依据 ADR 0006 新建最小 `url_import_preparations`。记录内部 UUID、user、owner instance、物理 download host/slot、总截止、业务状态、mediaId 绑定、独占 object key、写入结算、进程/本地责任、清理尝试/next/claim/原因，以及逻辑删除、创建/更新时间、version。到期扫描走索引与有界 batch；并发领取依靠短事务/唯一键，禁止先查数量再插入的竞态。

业务状态只有 `PREPARING → PUBLISHED / CLOSED`，终态不可恢复发布。清理状态独立 `ACTIVE / PENDING / DONE / EXHAUSTED`。同用户最多 1 活跃导入、同物理下载宿主最多 2；超出为本系统 429。名额覆盖解析、下载和对象 IO；资格关闭、客户端断线及租约到期不能证明物理执行结束。只有已确认退出的任务与已结算写入才可释放对应责任/名额。

顺序：

1. 按身份领取名额，创建持久准备责任及按 instance/operation 隔离的任务目录。原输入不写日志或持久准备表。
2. 锁外解析与下载；检查文件真实大小/格式，计算实际 SHA-256，保留 MD5 兼容值。
3. 写对象前锁内登记唯一候选键及写入中事实，随后锁外 PUT。PUT 超时或确认丢失为 UNKNOWN，不因 Future.cancel、stat 不存在或 DELETE 成功变成已结算。
4. PUT 已明确完成后，锁准备行并检查 PREPARING、期限和结算。短事务插入本次新媒体，原子写归属、来源、摘要、绑定并采用候选。既有媒体不能成为本次发布目标。事务外失效用户列表缓存；原件由 C-M 接管。
5. 提交确认丢失先重读持久准备绑定，再在准备锁外验证绑定媒体仍有效。不创建第二媒体。数据库不可查保留责任，不删可能已采用对象。绑定已删除只返回资源失效，不复活。

发布和清理在同一准备行裁决。清理先永久关闭发布资格并领取未采用资源，再锁外操作；PUBLISHED 原件不再由准备记录删除。已发布后不持准备锁反向锁已有媒体，删除沿 C-M，不回等准备锁。

## 3. 截止、重试与资源边界

| 边界 | 初值，均可配置且不可超越上级剩余预算 |
| --- | --- |
| 总请求 / 来源阶段 | 45 分钟 / 解析、下载、合并共 30 分钟 |
| 解析 / 单 HTTP / 对象保存 / 发布事务 | 60 秒 / 30 秒 / 10 分钟 / 10 秒 |
| 重试 | 仅确认瞬态 HTTP/下载分片最多 3 次含首次；工具整体不自动重启；拒绝目标、错成员及明确限制不重试。 |
| 资源 | 最终视频 2048MiB，任务全部中间文件/输出合计 6GiB；日志、单份解析元数据各 1MiB。 |

任务目录的内部布局固定为 Java 所有的 `/task` bind mount、supervisor 使用的 `source-request.json`/`source-result.json`/日志引用，以及 worker 专用的私有 `/task/work` scratch。supervisor 仅在 worker 运行期间临时开放任务根的穿越权限，任务根保持不可写，worker 不得直接写入任务根；确认 worker 树停止后，supervisor 不跟随 symlink，将 scratch 及其后代恢复为任务根原 uid/gid 和私有可清理权限，再恢复任务根原权限。`/work` 为容器内 tmpfs，承载工具请求、日志和临时输出，不能作为宿主任务目录的替代写入位置。

Java 专用客户端禁代理、自动跳转和跨跳连接复用；每跳批准 DNS 连接地址并保留 TLS 主机校验，拒绝非法协议、userinfo、私网/回环/链路/保留/部署网段。E1 工具必须走固定 Linux namespace/veth/nftables 受限入口，子下载器与 FFmpeg 同受约束；不允许回退宿主直接执行。入口持续约束进程树、真实网络及目录。缺边界按 `SOURCE_FETCH_UNAVAILABLE` fail closed。运行配置、工具版本与 Windows/WSL2 等价证据分别记录，脚本存在不等于 E1 通过。

## 4. 恢复与清理

重启或失效后只核对结果和清理，不接管业务下载，不补发布。其他实例不能用旧本地路径继续业务。工具树确认退出后回收目录。仍活动或未知的物理资源保留责任，可耗尽自动清理但不能冒称 DONE。

每项资源清理最多 5 次，失败后 1/2/4/8 秒退避并受扫描周期限制；预算、原因和结果持久化，重启不重置。只有写入结算、无采用且删除确认后才 DONE；未知写入即使 DELETE 成功仍保留未知。EXHAUSTED 由本地受控维护命令仅重开清理预算，不恢复下载/发布资格。清理领取和回写使用版本/claim 防止并发执行混淆。

## 5. 错误与客户端行为

stage 为 `INPUT / RESOLUTION / DOWNLOAD / PERSISTENCE`。reason 与 HTTP/业务码沿[全局 SPEC §8.2](../../../docs/prototype/SPEC.md#spec-api)：400 的 INVALID_SOURCE_URL/NETWORK_TARGET_REJECTED/NOT_SINGLE_VIDEO/INVALID_SHORT_LINK_TARGET，422 的 UNSUPPORTED_SOURCE/PLATFORM_ACCESS_RESTRICTED，503 的 SOURCE_RESOLUTION_FAILED/MEDIA_DOWNLOAD_FAILED/SOURCE_TIMEOUT/SOURCE_FETCH_UNAVAILABLE。对象或 DB 故障为 503、`SOURCE_PERSISTENCE_FAILED / PERSISTENCE`；大小/格式仍为 413/415，认证/归属/删除保持 401/403/404。平台限制必须有可靠证据，不把未知工具错误当平台限制，不冒充本系统 401/429。

两端区分已保存、确定失败、结果待核对及分析提交失败。明确成功先持久记录 mediaId，再继续后续动作；Web 手动分析，扩展另行串分析。网络/丢响应不自动重发导入。核对先读已有媒体列表，仅对用户选择的一个候选按需读来源；不能按 URL、时间或单新条目自动判唯一成功。用户明确确认候选后才能继续。重新核对只读。候选删除/403/账号变化停止，不能自动转成重新导入。

线索按后端地址及可信账号隔离，24 小时、每账号最多 10 条；Web local storage，扩展 chrome.storage.local。退出清当前账号；无可信账号旧客户端只在会话内，不从 token 解码猜账号。只存安全规范平台身份/通用 host、时间、确定 mediaId、有界目标/请求模式；扩展完成路由后保存经确认的实际模式，沿全局 SPEC 的作用域规则续用，不重新路由。不存签名原 URL、凭据或工具信息。重开只读核对，过期/淘汰如实提示本地线索丢失，不断言服务端失败。

## 6. 测试与交付

用户已确认五个 seam：成员/实际下载、E1、发布/回收、来源概览、两端交互。按纵向 Ticket 小步红绿；双平台真实下载、真实中间件、受控夹具及客户端替身分别留证，不混称。

自动化覆盖错误成员/批量/签名、DNS/重定向、缺边界、期限/树/目录、发布确认丢失、迟到 PUT、清理交错/预算、两账号/墓碑/列表兼容、核对零重发与分析分离。运行验收使用 curl 独立请求及断言、真实 MySQL/MinIO、浏览器点击/截图，记录实际工具/版本/样本与限制。完整 diff 包含新增文件，经两轴 review 与连续两轮无新增发现自审后提交当前分支。未授权 push。任一 E1/真实平台出口未验证，G-S 不标通过。
