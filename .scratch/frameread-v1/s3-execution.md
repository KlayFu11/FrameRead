# S3 实施与验证记录

日期：2026-11-22，Asia/Shanghai。分支 `wincodex/s3-source-alignment`，实施基线 `ca51a4b`，范围为用户确认后的 [C-S 1.0](s3/spec.md) 与三张 [Ticket](s3/issues/)。没有扩大到 S4 材料固定或 S6 分析受理。

业务实现、自动化和局部运行验证已完成；E1 完整出口及双平台真实下载未通过，**G-S 尚未验收，不能称 S3 阶段完成**。提交标识由包含本记录的提交确定。原有 `.gitignore` 修改不纳入提交，8 个旧 worktree 不变，未 push。

## 实现

- 来源适配独立确认 YouTube videoId、Bilibili BVID/P/cid，并核对下载条目；安全身份与临时请求材料分离。URL 获取只经 Docker 内 namespace/veth/nftables 入口，缺配置 fail closed，Java HTTP 逐跳批准连接地址。
- V6 扩展媒体来源及实际 SHA-256，并建立独立准备责任、同用户/物理宿主名额、原子发布和唯一绑定。对象 IO 在锁外，确认丢失先读绑定再验证归属/墓碑；期限不足或超时回滚发布，不创建第二媒体。
- 未采用资源采用持久的领取、回写、5 次预算与退避。未知 PUT 保留责任，迟到明确成功才能结算；已采用对象由媒体生命周期管理。本地维护命令只重开清理预算。清理日志仅记录内部 ID、资源种类、异常及根因类型。
- `GET /media/source` 校验归属和删除状态，投影 LOCAL、平台、通用或历史未知，S3 新媒体为 UNFIXED。列表形状不扩展。本地 multipart 和分片完成同时记录实际 SHA-256，保留 MD5 兼容。
- 两端丢响应先列媒体，用户选一个候选后读来源并明确确认，不自动再次导入。线索按后端/账号隔离，限制 24h/10 条；支持存储失败的会话内保留和跨窗口 Web Locks。扩展先记 mediaId，另行分析，持久记录实际模式，续用不重新 AUTO 路由。
- 工具整体及通用重试器采用单次尝试；Java 只重试明确瞬态。工具 HTTP 用绝对计时器，慢速持续响应也会终止本次工具及进程树。下载采用 native HTTP/HLS/DASH，FFmpeg 仅处理本地文件，禁止它另开网络下载路径。FFprobe 必须确认受支持容器及视频流。

## 验证环境与结果

使用本机 JDK 21.0.13、Spring Boot 3.5.9、Maven 本地缓存，以及现有 MySQL 8、Redis、MinIO、RocketMQ 和 Qdrant；没有替换原中间件。本轮 jar 已在 `127.0.0.1:9093` 实际启动，Flyway V6 和装配成功。最后的成员长度修复另由红绿测试和完整打包验证；未受影响的接口与页面证据复用。账号、会话、真实连接配置及原始接口文件只留本地忽略目录，不写入本记录或 Git。

| 层次 | 命令或操作 | 结果与证据边界 |
| --- | --- | --- |
| 后端全套及打包 | `server/mvnw.cmd -o -s ../runtime/s0-tools/maven-central-settings.xml -Dmaven.repo.local=D:/VScodeProject/FrameRead/runtime/s0-tools/m2 package`；S1/S2/S3_MYSQL_INTEGRATION=true，SOURCE_RUNTIME_TEST_IMAGE=frameread-source:s3-20261122 | 143 项，0 failure/error/skip；package 成功。本地脱敏日志 `tmp/s3-verification/s3-continuation-final-backend.log`，完成于 2026-11-22 15:11:31 +08:00。原实现 139 项记录仍留本地。 |
| 真实中间件接缝 | MediaSource/UrlImport/UploadSession 的 MySQL 集成测试，URL 保存使用真实 MinIO 和数据库 | 归属/墓碑/历史兼容、实际字节摘要、唯一发布绑定、提交确认丢失、删除不复活、并发名额、未知写入预算和受控重开通过；下载工具为明确夹具，不代表平台成功。 |
| 截止与迟到 PUT | 延迟媒体插入穿过剩余期限；受控 HTTP 服务读完真实字节后延迟 PUT 成功响应 | 先红后绿；发布超时回滚媒体与绑定；超时 PUT 仍活动，迟到成功才运行结算。后者是真实 SDK/HTTP 时序，不能替代真实远端持久结算证明。 |
| 来源 Java→Docker | `BoundedSourceRuntimeTest`，实际镜像和 30 秒期限 | SOURCE_TIMEOUT/RESOLUTION，确认整个容器停止、无视频发布。不是完整 E1 验收。 |
| Web | `cd client; npm test`；`npm run build` | 39/39 与构建通过；没有为文档或纯展示新增镜像式断言。 |
| 扩展及共享线索 | `cd extension; node --test` | 70/70 通过，含实际模式续用、非活动 409、两个 journal 并发及所有核对路径零重复导入。 |
| 工具回归 | 镜像内 `python -B -m unittest discover -s /tests -p 'test_*.py'`，只读挂载 runtime 测试目录、network none、临时 tmpfs | 5 项通过：伪装/纯音频拒绝与真视频接受；持续慢速 HTTP 超时；完整响应取消计时器；容器清理结果不明报错；删除确认丢失后成功查询无容器才认可清理。HTTP 测试只用容器自身回环夹具，不绕过生产 E1。 |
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

## 尚未通过的运行出口

续验最终镜像 `frameread-source:s3-20261122` 的 ID 为 `sha256:3407c0712c112bdf4af16d775f197b2532521eb52acf0dc08a73e80a831ffab0`，包含 Python 3.12.16、yt-dlp 2026.10.26、FFmpeg 7.1.5、Node.js 20.19.2。原实现镜像 ID `sha256:9ee308b1a05a2ab2f6e94d3b6071e63916ccde43c2dc0cc7b18d65233173ca40` 的公网探针为下述失败记录，不能混作新镜像已完成公网验收。

最终 `scripts/source-runtime/verify.ps1 -Mode probe`：公网 IPv4 TCP 可达；回环/私网/元数据及 IPv6 阻断；Python 子进程和 FFmpeg 同受限制。但 namespace 内 `example.com` 的 DNS 答案为 `198.18.0.32`，保留网段被正确拒绝，public_dns=false，整项退出非零。证据在本地临时目录 `frameread-source-proof-93e0bea8-9bbc-4c75-a485-68e930b4bd14`。普通 Docker DNS 的对照也返回该地址；只据此说明当前网络结果，不修改宿主代理或放宽拒绝网段。

只读核实的 Clash 运行配置为 TUN `any:53` 劫持、DNS `enhanced-mode: fake-ip`、范围 `198.18.0.1/16`。普通 Docker 查询 example.com、YouTube、Bilibili 均返回该范围；与来源正确拒绝保留地址的行为一致。未修改宿主代理、放行 Fake-IP 或通过显式代理绕过地址校验。用户已选择临时切换 redir-host，但尚未通知完成，依赖步骤等待其确认。

双平台实际 inspect/download 未成功，既有尝试及局限见 [Source 运行证据](../../scripts/source-runtime/VALIDATION.md)。仍需网络切换后实测新镜像公网 probe、Bili 默认/指定 P、YouTube 各入口、通用来源下载及实际 API/两端贯通。受控重定向/清单/片段/重绑定、资源与跨进程恢复已补证，不再列作全部未运行；6 GiB 物理全量传输仍未验证。未知 PUT 跨重启无法确认结算时会保守保留责任并耗尽清理预算，不能用 stat/DELETE 假定结束。独立 Linux 的部署复现延期到最终交付，不作为本地 S3 的新增门禁。

后续先补齐 E1 与 G-S 证据，失败门禁只阻止相关下载出口。S4 本地材料可按正式计划真实前置独立推进；不因本次代码提交自动开启下一阶段。
