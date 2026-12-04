# S3 实施与验证记录

日期：2026-11-22，Asia/Shanghai。分支 `wincodex/s3-source-alignment`，实施基线 `ca51a4b`，范围为用户确认后的 [C-S 1.0](s3/spec.md) 与三张 [Ticket](s3/issues/)。没有扩大到 S4 材料固定或 S6 分析受理。

**S3 已通过本机 E1/G-S 运行验收。** 业务实现、自动化、公网 MP4、YouTube watch/Shorts/短链/附 list 单视频、Bilibili BV/av/b23 与 P1/P2/P3、两端真实交互、8 媒体重启及删除回收均有实际证据。提交标识由包含本记录的提交确定。原有 `.gitignore` 修改不纳入提交，8 个旧 worktree 不变，未 push。

## 实现

- 来源适配独立确认 YouTube videoId、Bilibili BVID/P/cid，并核对下载条目；安全身份与临时请求材料分离。URL 获取只经 Docker 内 namespace/veth/nftables 入口，缺配置 fail closed，Java HTTP 逐跳批准连接地址。
- V6 扩展媒体来源及实际 SHA-256，并建立独立准备责任、同用户/物理宿主名额、原子发布和唯一绑定。对象 IO 在锁外，确认丢失先读绑定再验证归属/墓碑；期限不足或超时回滚发布，不创建第二媒体。
- 未采用资源采用持久的领取、回写、5 次预算与退避。未知 PUT 保留责任，迟到明确成功才能结算；已采用对象由媒体生命周期管理。本地维护命令只重开清理预算。清理日志仅记录内部 ID、资源种类、异常及根因类型。
- `GET /media/source` 校验归属和删除状态，投影 LOCAL、平台、通用或历史未知，S3 新媒体为 UNFIXED。列表形状不扩展。本地 multipart 和分片完成同时记录实际 SHA-256，保留 MD5 兼容。
- 两端丢响应先列媒体，用户选一个候选后读来源并明确确认，不自动再次导入。线索按后端/账号隔离，限制 24h/10 条；支持存储失败的会话内保留和跨窗口 Web Locks。扩展先记 mediaId，另行分析，持久记录实际模式，续用不重新 AUTO 路由。
- 工具整体及通用重试器采用单次尝试；Java 只重试明确瞬态。工具 HTTP 用绝对计时器，慢速持续响应也会终止本次工具及进程树。下载采用 native HTTP/HLS/DASH，FFmpeg 仅处理本地文件，禁止它另开网络下载路径。FFprobe 必须确认受支持容器及视频流。

## 验证环境与结果

使用本机 JDK 21.0.13、Spring Boot 3.5.9、Maven 本地缓存，以及现有 MySQL 8、Redis、MinIO、RocketMQ 和 Qdrant；没有替换原中间件。首次实施 jar 在 `127.0.0.1:9093` 启动，最终验证 jar 在 `127.0.0.1:9090` 启动并完成重启验收，Flyway V6 和装配成功。最终相关 Java 源码经 144 项完整测试及 package；未变化的接口与页面证据按下表复用，工具镜像另行实测。账号、会话、真实连接配置及原始接口文件只留本地忽略目录，不写入本记录或 Git。

| 层次 | 命令或操作 | 结果与证据边界 |
| --- | --- | --- |
| 后端全套及打包 | `server/mvnw.cmd -o -s ../runtime/s0-tools/maven-central-settings.xml -Dmaven.repo.local=D:/VScodeProject/FrameRead/runtime/s0-tools/m2 package`；S1/S2/S3_MYSQL_INTEGRATION=true | 最终 Java 144 项，0 failure/error/skip，package 成功；`tmp/s3-verification/localized-final-backend.log`，完成于 2026-11-22 16:39:34 +08:00。后续工具镜像改动另经最终镜像的工具全套、边界及 Java→Docker focused 验证，见文末。 |
| 真实中间件接缝 | MediaSource/UrlImport/UploadSession 的 MySQL 集成测试，URL 保存使用真实 MinIO 和数据库 | 归属/墓碑/历史兼容、实际字节摘要、唯一发布绑定、提交确认丢失、删除不复活、并发名额、未知写入预算和受控重开通过；下载工具为明确夹具，不代表平台成功。 |
| 截止与迟到 PUT | 延迟媒体插入穿过剩余期限；受控 HTTP 服务读完真实字节后延迟 PUT 成功响应 | 先红后绿；发布超时回滚媒体与绑定；超时 PUT 仍活动，迟到成功才运行结算。后者是真实 SDK/HTTP 时序，不能替代真实远端持久结算证明。 |
| 来源 Java→Docker | `BoundedSourceRuntimeTest`，实际镜像和 30 秒期限 | SOURCE_TIMEOUT/RESOLUTION，确认整个容器停止、无视频发布。不是完整 E1 验收。 |
| Web | `cd client; npm test`；`npm run build` | 39/39 与构建通过；没有为文档或纯展示新增镜像式断言。 |
| 扩展及共享线索 | `cd extension; node --test` | 最终 71/71 通过，含本地化 Bili 路径、实际模式续用、非活动 409、两个 journal 并发及核对零重复导入；`localized-extension-final.log`。 |
| 工具回归 | 最终镜像内 `python -B -m unittest discover -s /tests -p 'test_*.py'`，network none、只读测试挂载和 `/work` tmpfs | 8 项通过，新增大型无关字幕不拒绝单成员、投影仍有界且拒绝非有限值、真实 HTTP Range 原生下载与视频字节一致。既有格式、慢速 HTTP 期限及容器清理检查保持；`source-final-tests.log`。HTTP 夹具只用容器自身回环，不绕过生产 E1。 |
| 实际 HTTP | 独立 curl 请求、单独 Python 解析断言 | 两账号登录；真实一秒 MP4 上传；owner 来源 200/LOCAL/UNFIXED，other 403、匿名 401；列表字段兼容；删除后来源 404 且列表无该行；缺隔离入口 503/SOURCE_FETCH_UNAVAILABLE，私网 400/NETWORK_TARGET_REJECTED，纯 playlist 400/NOT_SINGLE_VIDEO。最新验证媒体 237 已删除。 |
| 实际页面交互 | Playwright 打开 Web 1280px 与扩展页面 420px，经登录、丢响应、选择第二个候选、看来源、确认、重开和退出；另开两个真实页面验证 Web Locks | 导入各一次，来源按需读；Web 进入工作区后手动分析；扩展分析 503 仍保存 mediaId；无 pageerror。截图已实际查看。HTTP 为明确 API 夹具，扩展 storage/tab 为 shim，未声称真实 MV3 安装或真实平台端到端通过。 |
| 工程静态检查 | 两个 PowerShell 脚本解析；`docker compose config --quiet`；`git diff --check` | 通过。最终自审状态见 [执行计划](s3/task_plan.md)。 |

## 审查及修复

fresh-context Standards 与 Spec 两轴独立只读审查，比较 `ca51a4b` 与工作区全部差异（含新增文件），原始报告保留于本地 `tmp/s3-verification/standards-review.md`、`spec-review.md`。规范轴发现 1 项清理根因丢失，已增加脱敏类型诊断；没有确认的 Fowler smell。

规格轴发现 5 项，全部已核实修复：AUTO 重开改变实际模式；多窗口线索覆盖；工具 HTTP 仅有空闲超时；准备创建后的 DB 故障误记解析/下载阶段；可配置超过两个宿主槽位。分别补红绿回归；工具 HTTP 和视频格式使用真实子进程/媒体工具夹具；多窗口锁另在两个浏览器页面确认。报告只代表其读取版本，后续完整自审针对最终差异，不将初始报告冒称零发现。

首次全套 136 项通过后 package 因验证实例占用 jar 而失败；停止本任务实例后，补上审查回归并重新 package 成功。最终自审又发现过长成员 ID 被截断后可能误判相同成员，补 `source-identity-red.log` 复现后改为拒绝过长身份，最终 139 项完整测试及 package 通过。此前增量构建曾缺 class，已重新编译后验证，不把环境失败当业务红灯。其他红绿证据分别保留于 `restriction-red.log`、`publication-deadline-red-verified.log`、`review-persistence-limits-red.log` 及对应 green 日志；客户端失败断言见本轮工具记录。

最终差异包含全部 70 个交付文件；成员长度修复后重新完成两轮完整自审，均无新增发现。第一轮核对生产代码、测试断言与冻结契约；第二轮沿成员确认、实际连接、原子发布、未知写入、清理和两端核对路径复核跨模块交接，并检查文档证据边界。两轮审查不代替下列尚缺的实际运行出口。

## 本机续验

续验基线为实现提交 `dd67174`，未改变 C-S。用户明确将独立 Linux 部署和 GitHub push 留到全功能完善后；全局 SPEC §8.3 允许 Windows/WSL2 上实测等价的下载隔离，独立服务器不是当前 G-S 的强制前置，仍需完成本机完整网络与真实平台出口。

| 验证 | 观察结果与边界 |
| --- | --- |
| 跨进程恢复 | `UrlImportProcessRecoveryTest` 4 项通过，真实 MySQL/MinIO、独立 owner JVM 强杀、新 JVM 恢复。覆盖存活 owner 阻止清理和释放、死亡后清理、UNKNOWN 写入及 5 次预算跨两个恢复 JVM 保留、已采用绑定和对象保留、媒体删除墓碑不复活。准备状态为明确故障注入，不是平台下载途中崩溃；恢复 resolve/download 被设置为失败断言。日志 `tmp/s3-verification/process-recovery-tests.log`。 |
| 受控网络与进程树 | `scripts/source-runtime/verify-boundary.py --image frameread-source:s3-20261122`，新镜像内生产 runtime，无源码覆盖。监听服务仅存在于测试容器的 namespace；同一降权客户端在移除过滤表时实际访问全部目标，恢复生产规则后私网/回环/metadata/部署网关/IPv6、重定向、清单片段、DNS 重绑定和 DNAT 目标被阻断。脱组孙进程完全回收，降权 worker 实际 CapEff/CapPrm 为 0、NoNewPrivs 为 1。 |
| 资源与 supervisor | 同一入口另起 4 个容器，真实执行 runtime.main；绝对期限、1 MiB 日志、1 MiB 元数据和缩小任务预算均正确拒绝，容器停止。实际文件大小限制验证 2 GiB 内接受、再写 1 字节 EFBIG；6 GiB 为稀疏文件逻辑计量，不是 6 GiB 物理传输。最终证据 `tmp/s3-boundary/positive-control-final-20261122/evidence.json`。 |
| 真实 MV3 | Chromium 156.0.8078.4 独立上下文装载 unpacked extension，service worker 完成 side panel 行为登记。真实 chrome.storage 保存 mediaId/实际模式，关页重开续用、只导入一次、只 AUTO 路由一次、退出清理通过，无 pageerror，截图实际查看。API 为明确夹具，sidepanel 文档在扩展标签页，未声称真实平台或侧栏外壳点击通过。证据 `tmp/s3-verification/mv3-evidence.json`。 |
| 最终回归 | 后端 143 项及 package、镜像内工具单元 5 项通过。Web 39 项及 build、扩展 70 项的代码及依赖未变，复用既有证据。 |

受控进程测试先暴露真实缺陷：父入口缺少 KILL，不能终止 UID65534 工具；仅补 KILL 仍无法枚举脱组成员，需要可信父进程的 SYS_PTRACE；另有 namespace 采样后孙进程退出但未最后回收的僵尸竞态。已补两项父进程能力、调整采样/回收顺序，修复前失败记录与新镜像通过记录分别保留，未向降权工具开放能力。验证容器和本次测试 JVM 均已退出，测试数据清理完成。

续验审查使用 `dd67174` 对比当前改动及新增文件。委派工具的两轴任务正文丢失，未把空回复算作完成；改用两个独立只读 CLI 会话，报告留在 `tmp/s3-verification/followup-standards-review.md`、`followup-spec-review.md`。规格轴无可行动发现；规范轴发现 2 项：网络阻断缺少部分可达对照、Docker daemon 失败时无法确认清理却被忽略。已补真实监听及移除/恢复过滤表的对照，先复现缺对照的失败再通过；清理结果不明的回归先红后绿，另验证成功空查询的正常结算。

修复后两轴独立复核均无新增发现，报告为 `followup-standards-recheck.md`、`followup-spec-recheck.md`。主代理随后对本次全部 16 个交付文件完成两轮完整自审：第一轮核对权限、进程退出、网络对照、资源出口及恢复断言与冻结契约；第二轮以测试可能误通过为前提，复核真实依赖/故障注入边界、清理判定、跨模块调用及文档证据范围。两轮均无新增发现；最终 PowerShell 解析与 `git diff --check` 通过。仅提交续验修复和证据记录，G-S 保持未验收。

## DNS 切换后的真实运行

首次 DNS 切换后的镜像为 `frameread-source:s3-20261122`，ID `sha256:3407c0712c112bdf4af16d775f197b2532521eb52acf0dc08a73e80a831ffab0`。后续用户原始样本暴露三处缺陷，经红绿修复后改用文末最终镜像；工具版本仍为 Python 3.12.16、yt-dlp 2026.10.26、FFmpeg 7.1.5、Node.js 20.19.2。验证后端在 `127.0.0.1:9090`、Web 在 `127.0.0.1:5173`，复用现有中间件和隔离验收账号。

切换前，原实现镜像 `sha256:9ee308b1a05a2ab2f6e94d3b6071e63916ccde43c2dc0cc7b18d65233173ca40` 的 probe 因 `example.com → 198.18.0.32` 被正确拒绝而失败；旧证据 `frameread-source-proof-93e0bea8-9bbc-4c75-a485-68e930b4bd14`。用户通知 redir-host 已切换后，普通 Docker 对照和新镜像 namespace 的 DNS 都返回公网地址。执行 `./scripts/source-runtime/verify.ps1 -Image frameread-source:s3-20261122 -Mode probe -Seconds 60` 通过，`public=true`、`public_dns=true`，私网/回环/metadata/IPv6、Python 子进程及 FFmpeg 阻断仍生效。新证据为 `tmp/s3-verification/redir-host-public-probe.log`、临时目录 `frameread-source-proof-622c02e9-de28-4dc9-b8c1-df0838f75fd0`。Agent 未修改宿主 Clash、全局网络或拒绝网段。

| 真实路径 | 实际结果 | 本地证据，均在 `tmp/s3-verification/` |
| --- | --- | --- |
| 通用公网下载与保存 | `https://www.w3schools.com/html/mov_bbb.mp4` 经工具和 API 保存为媒体 301；GENERIC、host 脱敏、UNFIXED，另一账号读取来源 403。MinIO 实际读回 788493 字节，MP4 头、数据库 SHA-256 一致。 | `live-generic-import.json`、`live-generic-source.json`、`live-byte-evidence.json` |
| YouTube watch | `https://www.youtube.com/watch?v=jNQXAC9IVRw` 保存为 302；成员 `jNQXAC9IVRw`、标题 Me at the zoo、19 秒、UNFIXED，另一账号读取 403；实际对象 744412 字节、MP4 头和摘要一致。 | `live-youtube-watch.json`、`live-youtube-source.json`、`live-byte-evidence.json` |
| YouTube 短链 | 真实 MV3 提交 `https://youtu.be/jNQXAC9IVRw` 保存为 305；来源成员、19 秒和对象摘要一致，实际读回 744412 字节。 | `mv3-live-evidence.json`、`live-short-evidence.json` |
| Bilibili 初次失败记录 | `BV17x411w7KC` 默认入口 API 导入失败；`?p=1` 工具 inspect 确认成员，download 返回 HTTP 567。未归因为已确认的平台权限限制；后续原生 Range 修复及用户样本成功见文末。 | `live-bilibili-default.json`、`bilibili-diagnostic-9462b47be7/`、`bilibili-real-download-a7d8bbac62/` |
| Web 真实交互 | 经实际登录表单保存通用 MP4 303；YouTube 304 已提交成功后，刻意丢弃成功响应。页面手选 304、按需读来源、明确确认进入工作区，刷新保留线索；导入仅 2 次，零自动分析，无 pageerror。 | `web-live-evidence.json`、`web-live-observations.json`；`web-live-saved.png`、`web-live-reconcile.png` 已实际查看 |
| MV3 真实交互 | 实际登录/保存/列表/来源 API 与 chrome.storage 完成 305 保存、GENERAL 模式续用、关页重开；通用来源 306 提交成功后丢响应，再手选、读来源、确认。仅 2 次导入；3 次明确分析 503 注入均发生在请求到达后端前，未启动后续材料/分析业务。退出清空线索，无 pageerror。 | `mv3-live-evidence.json`、`mv3-live-observations.json`；`mv3-live-saved.png`、`mv3-live-reconcile.png` 已实际查看 |
| 真实保存后重启 | 重启前后的 301～304 仍为 COMPLETED、唯一 PUBLISHED/DONE 绑定且不占活动名额；301/302 来源逐字段相同，实际对象摘要一致。 | `live-restart-after.tsv`、`live-restart-evidence.json` |
| 删除与回收 | 301～306 经归属 API 删除后，来源全部 404、两账号列表均不可见，墓碑和媒体清理全部 DONE；3 个先前签名对象 URL 实际返回 404。两个隔离验收账号下的 7 条未发布准备记录均 CLOSED/DONE，未生成半发布媒体；本任务来源容器已清理。 | `live-tombstones.tsv`、`live-delete-evidence.json` |

MV3 首次真实登录暴露运行配置缺口：Spring CORS 白名单仅有 Web 地址，携带实际扩展 origin 的登录返回 `403 Invalid CORS request`。仅为本任务验证实例加入 `chrome-extension://njbdhclaclccbbpmbfedphahhimhbmnl` 后重启，真实扩展登录及后续 API 通过；没有修改全局网络或启用通配 origin。[扩展说明](../../extension/README.md#配置)和 `.env.example` 已记录按实际扩展 ID 配置的方法，未改用户本地 `.env`。侧栏页面仍在独立扩展标签页验证，浏览器侧栏外壳的工具栏点击未验证。AUTO 实际模式续用沿用先前明确 API 夹具证据，此轮真实路径使用 GENERAL，未把二者混称。

旧 YouTube 样本 `BaW_jenozKc` 在 DNS 恢复后被工具明确报告 unavailable；替换为实际可获取的 `jNQXAC9IVRw`，没有将旧样本写为成功。上述测试媒体全部为本任务创建且已删除，凭据、原始签名响应和工具材料只留忽略目录。

## 用户样本修复与最终镜像

用户提供的原始 Bili 链接包含 `/zh-Hans/video/`，旧解析错误拒绝为非单视频；后端和扩展按这一已观察路径作最小兼容，仍规范为 `/video/BVID?p=N` 并核对 BVID/P/cid 和下载成员。用户 YouTube 视频的完整工具材料含约 11.2 MB 无关自动字幕，旧校验误拒绝；现只校验交接需要的 7 字段投影，维持 1 MiB、有限值与安全字段约束。Bili CDN 的普通 GET 返回 567，原生下载器采用 4 MiB HTTP 分块发送 Range，不增加全局请求头、外部 downloader、cookies 或重试次数。

三处修复均有失败复现与回归：`localized-source-red.log`、`source-metadata-red.log`、`source-range-red.log`。最终后端 144、Web 39/build、扩展 71、工具 8 项通过。最终工具镜像 `frameread-source:s3-20261122-final`，ID `sha256:2960ebcfd29fec595395a021129203a1127e6d25b309583a90445338ad4d2e99`；5 组受控边界无 runtime 源码覆盖，通过记录 `tmp/s3-boundary/source-final-20261122/evidence.json`。最终 Java→Docker focused 检查通过，1 项、47.93 秒，`source-final-java-docker.log`。中间镜像较高并发下曾有 `executionSettled` 断言失败，保留 `source-metadata-java-docker.log`，未改断言或计为通过。

DNS 后来再次出现 Fake-IP，相关失败不算平台通过。用户重新应用 redir-host 后，宿主和 Docker 实测为公网应答，再运行以下正式接口与页面；没有改全局代理、放行保留地址或提高资源预算。

| 最终真实路径 | 实际结果 | 证据，位于 `tmp/s3-verification/` |
| --- | --- | --- |
| 用户 Shorts | `zznrzSDptYU`，媒体 307，45 秒，UNFIXED；实际 3575750 字节、MP4 和数据库 SHA-256 一致 | `user-shorts-byte-evidence.json` |
| 用户 youtu.be | `GrNbuWWJYiI`，媒体 339，1200 秒，UNFIXED；实际 92642800 字节、MP4 和摘要一致 | `user-youtu-be-byte-evidence.json` |
| 用户原始 Bili P2 | 保留 `/zh-Hans/video/` 原始输入，经正式接口保存媒体 340；`BV1TJxCzSEEZ`、P2、cid39527253398、394 秒；实际文件 393.508571 秒、33863152 字节、摘要一致 | `user-bili-p2-redir-byte-evidence.json` |
| 用户原始 Bili P3、真实 MV3 | 实际活动标签页抓取原始本地化路径，保存 341；P3、cid39527253717、434 秒；文件 433.841633 秒、20507396 字节、摘要一致。仅分析 503 在后端前明确注入；导入一次、无 pageerror | `mv3-bili-p3-evidence.json`、`user-bili-p3-final-byte-evidence.json`、`mv3-bili-p3.png` 已查看 |
| Bili av 缺省 P1、Web | aid 由平台公开 view 确认，Web 实际输入 `av115344316368291`、无 p，保存 342；P1、cid32961267332、390 秒；文件 389.143946 秒、47801434 字节、摘要一致。成功响应刻意丢弃后手选核对，刷新零重导、零自动分析、无 pageerror | `web-bili-default-evidence.json`、`user-bili-p1-default-byte-evidence.json`、`web-bili-default.png` 已查看 |
| 真实 b23 短链 | 从公开 issue `mytv-android/myBV#7` 找到 `https://b23.tv/XAt3NMR`，实际跳到 `BV1FykdYzELQ` 并保存 343；P1、cid27507229004、100 秒；文件 98.922667 秒、22885718 字节、摘要一致 | `public-b23-hdr-byte-evidence.json`、`public-b23-XAt3NMR-member.json` |
| YouTube 附 list 单视频 | 从实际 `WUvTyaaNkzM` 页面取得 `watch?v=9vKqVkMQHKk&list=PLZHQObOWTQDMsr9K-rj53DwVRMYO3t5Yr`，正式 API 只保存 345；规范来源仅含选定 videoId、1010 秒、UNFIXED，实际文件 1009.812608 秒、37030589 字节、摘要一致 | `public-list-short-evidence.json`、`public-youtube-list-short-byte-evidence.json` |
| 最终镜像通用 MP4 回归 | 正式 API 保存 344，GENERIC；788493 字节、MP4 头及摘要一致 | `final-generic-byte-evidence.json` |

另一个真实 b23 样本 `xSsunUP` 跳转有效，但工具解析反复访问平台 API 后达到 60 秒绝对期限，未发布媒体；保留失败及诊断，不把它归为确定平台权限限制。YouTube 附 list 的首个真实页面链接在客户端 300 秒超时后仍由服务端执行，Agent 只读核对，没有再次导入；最终 CLOSED/DONE 且无媒体。改用上述较短真实页面链接已通过，保留首个样本失败，不推断未留证的最终工具错误。原始链接不拼造，用户无需再找技术格式。

最后 8 个代码/测试文件相对 `b6f51dd` 经两个独立只读 CLI 会话作规范轴和契约轴审查，均无可行动发现；报告 `final-standards-review.md`、`final-spec-review.md`。静态审查不替代本页真实运行证据。委派服务曾报权限/日配额错误，未将失败或空报告算作审查通过。

## 本机 G-S 收尾

最终 8 个媒体（307、339～345）跨后端重启后，来源逐字段相同，实际对象摘要均与数据库一致；唯一发布绑定保持 PUBLISHED/DONE，不占用户或宿主活动名额。`final-restart-evidence.json` 与 `final-before-restart.tsv`、`final-after-restart.tsv` 保留核对证据。新增 Bili 媒体另验证非归属账号 403、匿名 401。

随后全部经归属 API 删除：来源及先前签名对象均为 404、两账号列表不可见、来源 payload 清空且墓碑清理 DONE；17 条未发布准备记录均 CLOSED/DONE，活动数和未结算关闭数均为 0。证据 `final-delete-evidence.json`、`final-tombstones.tsv`、`final-preparation-cleanup.json`。测试来源及边界容器无遗留，未触碰用户其他媒体。三张 Ticket 已 resolved，交付计划回写本机 G-S 通过；完整最终差异自审和 commit 收尾另见[执行计划](s3/task_plan.md)。

最终 17 个交付文件已完成连续两轮无新增发现的完整自审。综合审计核对全部测试计数、8 媒体字节证据、重启及删除结果、5 组边界和 50 条相对链接，并确认最终镜像内 worker 与当前源码 SHA-256 一致；结果 `final-acceptance-audit.json` 为 passed。本任务验证后端已停止，原有中间件保留；提交排除用户 `.gitignore` 和本地凭据及原始工具材料。

受控重定向/清单/片段/重绑定、资源与跨进程恢复已补证；6 GiB 为稀疏计量和缩小预算验证，未做全量物理传输。未知 PUT 无法确认结算时保留责任，不能用 stat/DELETE 假定结束。独立 Linux 部署按用户要求留到最终交付，侧栏外壳工具栏点击未测；这些限制不冒充已通过。本次未自动进入 S4 或 S6，未 push。
