# S12 独立复现执行记录

2026-11-28～29。依据：[对齐](s12-alignment.md)、[协议](s12/spec.md)、[计划](s12/task_plan.md)。A3-01～20、22 功能工程验收、最终审查与授权集成完成；A3-21 按用户决定后置，未执行。受控接缝、历史证据与失败重试分别记录。

## 实例与版本

- 专用 `FrameRead-S12`，Ubuntu 24.04.5 LTS、WSL2 内核 `6.6.87.2-microsoft-standard-WSL2`，Linux checkout `/root/frameread-s12`。发行版资产 SHA256 `bb415d824822c4b878125729af451a5d18fb13d1cf5cbed9a7393ad64ac6039e`。
- 独立 Docker Engine `29.1.3`，ID `929729e8-e0d2-4d8c-a802-b97b8753e7f8`，root `/var/lib/docker`，socket `/var/run/docker.sock`；Compose `2.40.3` / project `frameread-s12`。未复用旧业务数据或 Docker Desktop socket。
- JDK 21、Node 22.23.5、Python 3.12、FFmpeg/ffprobe 6.1.1、Tesseract 5.3.4（eng/chi_sim）。Node 资产 SHA256 `cdeb8670a0c81f51b4dc4ac61919f9b1ad917b304bf8221eb939570663d240f8`。
- 实测总内存 `8127672320` 字节、20 CPU、2 GiB swap，为 WSL 共享资源事实，不是独占配额。未改全局 WSL 配置或停止其他实例。
- API `19190`、Web `15173`、MinIO `19000`。UI token 直连专用 API 核对归属，业务请求只允许配置的两端 origin；对象签名地址不改写。私有配置及 Cookie 权限 600，不提交凭据、会话或 profile。
- 生产来源镜像 `sha256:66d07eafaa56443bbd01e157cd7474d56d83960227d76eaebd64e864955dfa41`，物理夹具 `sha256:dca3a73c85afa761e954c994d8c44ee2089eb6fd7afa39eb80a03a99321f3b62`。夹具不配置为应用来源镜像，镜像内生产文件与源码摘要交叉核对。
- MinIO Quay 拉取受限后，沿仓库 Dockerfile 从同版本官方二进制独立构建，固定 SHA256 `7c5bd8512c6e966455b1d198209358b2d191c77a83ab377c4073281065fb855f`，版本 `RELEASE.2025-09-07T16-13-09Z`。
- 正常 Java 产物在 `1b4ea5c` 构建，后续 `server/src/main`、`client/src`、`extension` 对该点无变化。来源容器和验收脚本另按提交及 SHA256 关联，不以 Linux clean status 代替 Windows 挂载脚本身份。

## 原模块修复

S12 发现的问题回到原模块修复，没有新增业务完成状态或恢复权威。

| 问题 | 修复与证据 |
| --- | --- |
| OCR 混入 Tesseract stderr | `9f9dc33` 分离输出流；新材料无诊断污染，旧材料保留。 |
| 追问误称字幕为语音/ASR | `31b4a19` 红灯、`b6fddcb` 传递实际 source/precision；真实回答明确 PLATFORM_SUBTITLE/CUE。 |
| 跨 JVM owner epoch 漂移 | `299e3f7` 使用 Linux boot ID/start ticks；活 owner 拒清理，死亡后另 JVM 恢复，身份不可读时保留。 |
| 最大合并填满 tmpfs | 任务内磁盘 scratch、同文件系统交接，单文件 2 GiB/任务 6 GiB/6g/2 CPU 及原 tmpfs 上限不变；补 uid/gid 恢复、不可写根与嵌套清理回归。 |
| 成功交接丢 metadata | `83afe02` 真实小合并红灯、`3641bf8` 保留 worker 结果，新镜像小合并及真实 YouTube media271 导入通过。 |
| 验收误判 | 字幕引用 19 项正反例涵盖毫秒区间、相邻引文/时间/来源，原回答只读复核；`3ff81aa` 强制 oversize 同时满足 MEDIA_TOO_LARGE 与原生证明，权限测试增加 scratch 可写正例。 |

## 自动化与真实旅程

Linux 证据根目录为 `/root/frameread-s12/runtime/s12/`，Windows 为主仓库忽略目录 `tmp/s12-bootstrap/`。下表使用运行目录名，原失败和私有原始证据未删除。S11 业务代码及其原有真实/受控证据见 [S11 执行记录](s11-execution.md)。

| 检查 | 实际结果与边界 |
| --- | --- |
| Web / 扩展 | Web 82/82、build；扩展 84/84，零跳过。S11 源码与 S12 纳入版本一致。 |
| 后端 | `backend-final-tests.log` 最终全量 472/472，零失败/错误/跳过，开启真实 MySQL/Redis/MinIO/Qdrant/来源容器/FFmpeg。设施测试中的模型与故障接缝仍属受控。 |
| 工程入口 | 最终 Linux Node 19/19、配置及标准库遮蔽 5/5；`source-container-final-tests.log` 在固定生产镜像依赖中 26/26。宿主直接运行缺 yt-dlp 的失败保留，不计通过；scratch 7 项包含在最终来源组。物理自检及 oversize 原现场反例回放通过。 |
| 本地 API | `api-local-02`：media139/140/141，fresh ASR/帧/OCR、同用户独立 REPORT_REUSE、跨用户隔离、删源后目标可读、重开零调用、专用播放通过。首轮 120 秒耗尽保留；正常实例改为 240 秒后通过，其他预算不变。 |
| 权限 / 泛 HTTPS | `auth-generic-03`：owner 报告/实际 JPEG 有效，other 同报告/帧拒绝；wrong Bearer、专用账号退出后 Bearer 均 401。公开 w3schools mov_bbb 导入 GENERIC/UNFIXED，media274，实际播放 788493 字节，ffprobe 10.026667 秒，模型账本 0。未知元信息时长保留 null。 |
| YouTube fresh | `platform-youtube-final-01` media272：MANUAL/en 6 cues、fresh 报告/追问、零 ASR、AVAILABLE 帧及 OCR EMPTY。原断言误拒毫秒区间，`consumer-millisecond-recheck.jsonl` 对同一原报告/回答只读复核均 true，原失败保留。此前 `platform-youtube-02` 整链通过。 |
| Bilibili fresh | `platform-bilibili-final-02` 全断言通过：BV1J94y177Nt P65/cid1359963669、AUTO/zh 11 cues，报告/追问均消费实际原文/时码、零 ASR、帧/OCR 仍处理。`final-01` 解析 503 保留，独立公开元数据探针恢复 HTTP200/code0 后一次有依据重试。 |
| 原 fresh 修复复验 | media205 原报告与修复后追问，`followup-bilibili-final-01/consumer-adjacent-recheck.jsonl` 均 true，材料指纹不变；第一 cue 为 0–6500ms，回答 00:00–00:06 符合实际精度，未拼接原文。 |
| 四模式 / AUTO | `modes-clean-02` 干净材料 media145 全四模式及 AUTO 通过，核对目标/模式段落/计划/Critic/调用账本。原 REVIEW 超预算保留，明确简洁目标后仍保留全部必需章节。 |
| 实际 Web | `web-manual-analysis-01` 保存后手动开始仅一次；`web-report-final-04` 登录、报告、反馈、真实追问、Markdown、MinIO 播放、实际 30 秒定位、刷新回读零新提交、窄屏/控制台通过，截图已查看。同名卡片按真实媒体日期唯一匹配。 |
| TXT / MP3 | `web-exports-final-03` 实际下载文本 1259 字符，等于已有转写；MP3 1005200 字节，ffprobe 65.044898 秒/44100Hz/双声道。无新 ASR/分析/导入 POST，截图已查看。 |
| 实际 MV3 | `mv3-journey-01` 真 worker、登录、导入串接分析、SSE、浏览器重开无新提交。`mv3-cdp-trusted-timestamp-11` 为 Edge158 原生侧栏，恢复 media270，可信输入 isTrusted=[true,true]，实际定位 5.000 秒，另一真实视频拒绝，定位 POST 为 0，截图已查看。旧 DOM.click 记录不计真实输入。 |
| 显式修订 | `revision-replay-01` 修订部分通过 HTTP/真实 MQ 从 PROCESSING 至 COMPLETED，media272 新完成 `d37e5164-548a-4ef6-9a20-f31a34bb412c`。管理员列表真实可读；因未命中对应失败行，脚本整体 false，不算重放通过；临时测试角色已恢复。 |
| 真实失败 / 管理员重放 | `replay-fault-02` 全部通过。仅对本次新账号上传的 media335 临时移除已核验备份的视频对象，HTTP 提交后经实际 MQ 从 CONSUMING→RETRYING→DEAD_LETTERED；恢复相同字节，再经管理员 HTTP 重放至 COMPLETED，完成 `558b5a6c-4865-4a7d-8030-74e523fd66a7`。失败行33具有 replayAdmission/broker receipt，临时测试角色已还原 USER，原模块处理全部状态。首轮 helper 把对象 URL 当 key 的失败保留，未执行删除。 |
| 迁移 | `migration-01` 空库 13 条，受控非空 V6 升级 7 条至 V13，payload/due/SENT 保留、validate、重复 0 条通过，只操作两个独有测试 schema。 |
| 故障接缝 | 完整 Maven 的 UploadSession/LegacyCutover、UrlImportProcessRecovery、AnalysisRecoveryMysql 等真实设施测试覆盖回执丢失、owner 死亡、台账/通知/代次/过期/迟到写入。消费/重放/预算故障按原模块受控 seam 验证，不宣称公网供应商真实故障。 |
| 三层重启 | `reopen-after-final-regression`、`reopen-after-compose`、`reopen-after-wsl` 均通过：media143 完成 `9cd4c610-853b-4eba-a49f-a8c5f9648402`、报告 SHA256 `67c4b334ff123635919adb035f8ddd1aba2357b2f0da8b8ffe4ddaa698bf4864`、调用账本 8→8。仅终止 FrameRead-S12，重启后 Engine ID 不变。持有入口陈旧状态替换暴露 PowerShell null 转换问题，使用 NullString 后另作真实 hold/status 复验。 |

golden `evaluation-01-summary.json`：原样例与 0.8 门槛，4/4 通过，无 Critic 警告。用户单独批准了这四个固定上下文外发，未修改样例或阈值。

## 体积与资源

公开教程 65 秒截取 SHA256 `3586a3dac8cc44eb5f7d5ec50f366fcce1c02aeb77762341515d4520fed8256a`。`api-local-02` 提交至观察终态 source/复用/foreign 为 191.173/3.135/93.775 秒，轮询间隔 3 秒，不是精确服务阶段耗时。

`reuse-final-01` source145→target269，独立完成、相同报告 hash，source 调用 29→29、target 始终 0。复用 5.453661 秒；20 次回读 min/median/max 为 0.037510/0.054989/0.115055 秒，身份/报告均不变。三阶段各两个真实资源快照，六设施均采到。Java 复用 RSS 560132096→582578176 字节、存活 PID CPU +5.92 秒；回读 RSS 577028096→580751360 字节、CPU +3.36 秒。窗口含采样/SQL 开销，不是峰值、SLO 或优化收益。

| 物理检查 | 结果与限制 |
| --- | --- |
| 精确 2 GiB | `physical-source-fix-all-01` progressive 个例实体传输/分配/摘要/实际视频流通过。同次 aggregate 因另一个 task 夹具失败为 false，不写整组通过。 |
| 2 GiB+1 | 同次 oversize 原生拒绝且 MEDIA_TOO_LARGE；`review-oversize-replay-01.json` 对原现场回放及泛 reason 负例通过。是提前拒绝，不是完整超限实传。 |
| 任务 6 GiB | `physical-source-task-03` 精确 6 GiB 存活、真实追加 1 字节由 supervisor 终止；明确替换故障 worker，不冒充平台下载。 |
| 新镜像最大合并 | `physical-coexist-maximum-01` 近 2 GiB H.264+音轨、生产 Merger、实体分配/摘要/音视频流通过，168.931 秒，memory.peak 4205150208 字节、OOM 0。OCR 与容器未充分重叠，不计作 OCR 共存。 |
| OCR 共存 | `physical-coexist-maximum-02`、`coexist-ocr-production-02.jsonl`、`coexist-final-summary.json` 全通过。生产 OcrUtils 实际112次，和最大合并重叠133.960秒，交集56个快照均有应用及六设施；合并144.403秒、cgroup memory.peak3649097728字节、OOM0。采样 WSL MemAvailable 最低4781817856字节、SwapFree最低0，应用组RSS最大681746432字节。共享swap已有使用，不能据此宣称无宿主竞争；为受控并发实验，不代表任意长视频复杂度。 |

旧 ENOSPC 现场保留，原 tmpfs 实际容量 4278190080 字节不足。修复只调整 scratch 布局，未增加既定预算。旧体积用例对应旧镜像，新协议/平台/最大合并对应当前镜像；不同版本不混淆。采样最大值不是绝对峰值，WSL 内存共享，短命子进程可能遗漏；无可宣称的同条件模型性能优化收益。

## A3 签收索引

运行旅程与原模块测试组合使用，边界见上表。

| A3 | 适用证据 |
| --- | --- |
| 01 | auth-generic-03、Web 登录/退出，MediaSourceServiceTest、MediaEvidenceFrameTest。 |
| 02 | 真实 Web 上传；UploadSessionMysqlIntegrationTest、LegacyUploadCutoverMysqlIntegrationTest、ChunkUploadServiceTest。 |
| 03～06 | 双平台真实身份与失败；SourceServiceTest 15 项含 b23/defaultP1、av/P2、shorts/watch/list/time、频道/合集拒绝；变体为受控 SourceHttp/Executor，不称全部真实平台实跑。UrlImportMysql/ProcessRecovery 关联发布、未知与恢复。 |
| 07～09 | SubtitleSelection、SourceSubtitleService/Runtime 的多轨/坏轨/回退，加双平台 fresh 原文/指纹/消费者/零 ASR/帧 OCR。 |
| 10～11 | 本地真实 ASR/画面；VideoContextMaterials/Lifecycle、SegmentedTranscription、FixedMaterialFlowIntegration、VideoEvidenceRetrieval、RetrievalSnapshotMysql、QdrantVectorStore 的精度/容错/检索。 |
| 12 | modes-clean-02、模式及 Agent 单测，AUTO 同目标普通重发零新工作。 |
| 13 | Web30s/nativeMV3 5s 实际定位、三类导出、模式化结构/警告自动化与 golden4/4。 |
| 14～16 | api-local-02、reuse-final-01、Web/MV3 重开、真实反馈/追问/修订；FixedMaterialReuseIdentity、ReportReuse、AgentCheckpoint、AnalysisInteraction/Status 的作用域、语言/P、迟到边界。 |
| 17 | replay-fault-02 真实 HTTP/MQ 失败/管理员重放终态；VideoAnalysisConsumer、AnalysisWorkRecovery、FailedAnalysisTaskLifecycle、AnalysisDispatch、AnalysisRecoveryMysql、AgentExecutionBudget 的其余边界。 |
| 18 | 实际播放/删除、Markdown/TXT/MP3、泛 HTTPS/MV3；MediaLifecycleMysql、MediaResourceMysql 的删除竞争/资源保护。 |
| 19 | migration-01、真实设施/来源边界/权限；参数/网络/路径/渲染/限流自动化，区分受控失败。 |
| 20 | Maven/Node/Vue、实际 Web/MV3 和三层重启的同完成/报告/账本回读。 |
| 21 | D1 后置、未执行、不计通过，Task02 独立跟踪。 |
| 22 | 主链/复用/回读资源基线、原生体积和共存实验，无优化收益声明。 |

用户已批准公开样本向现有 DeepSeek/Ark 外发，以及四个 golden 上下文评估；初次范围不明确被自动审批拒绝的动作未执行。完整diff含新增文件经独立Standards/Spec与主代理反证审查，发现的问题修复后重新核对，最终连续两轮未发现新的阻断问题。

## 集成结果

- S11 原工作区提交 `a30af3f`，S12 最终交付提交 `6aef34f`；以 `c68a4b2` 合并回 `wincodex/docs-s11-web-design-alignment`。三份文档冲突采用最新确认的 D1 后置及验收记录，业务代码无冲突。
- 合并时整棵树与验收 S12 的 tree ID 均为 `719d48f1f6a9dbeeb8b82894c4f255ec39d53203`。后续收尾仅更新文档，不改变被验证代码。
- 指定 `.worktrees/s12-acceptance-alignment` 已通过 `git worktree remove` 移除，八个历史 worktree 保留；S12 分支 ref 保留供回溯。原 `.vscode/settings.json` 字节未变，使用仓库本地 exclude 保留。
- 主仓库与独立 Linux 的运行证据、凭据及实例均保留，不随 worktree 清理删除。没有 push。
