# S1 执行记录

日期：2026-11-20；分支 `feat/frameread-java`，基线 `085e2eb`。正式阶段与范围见[交付计划](delivery-plan.md#delivery-slices)，合同见 [C-M 1.0](s1/spec.md)，决策追溯见[对齐记录](s1-alignment.md)。

## 当前状态与完成标准

设计确认、Q1 采用、C-M 1.0 公共面冻结，Ticket 01～03 已完成。S1 实现、自动化、Windows G-M 与两轴连续两轮完整审查均通过。按用户和 implement 授权在当前分支形成本地阶段提交，不 push；准确提交号由包含本记录的 Git 提交查询，避免自引用提交号。

## 实施计划与责任

| 阶段 | 目标、文件与验证 | 状态 |
| --- | --- | --- |
| 公共面 | `s1/spec.md`、`s1/issues/`；媒体行、归属、写回、清理与通知合同，引用冻结需求。 | 已冻结 |
| 删除与恢复核心 | `MediaFile`、`MediaFileMapper`、附加迁移、`MediaLifecycleService`、`MediaService` 和 cleanup。 | 通过 |
| 后台提交与通知 | Checkpoint、分析、消费、转写、重放和事件；删除缓存回读与晚到写回回归。 | 通过 |
| 资源与两端 | VideoContext、MinIO、Qdrant、Web/扩展；独占资源与失效通知回归。 | 通过 |
| 集成验收 | 真实 MySQL 并发、MinIO/Qdrant/Redis、清理故障、重启及本地重试；双账号 curl API、实际 Web 和 MV3。 | Windows G-M 通过 |
| 收尾 | 全量测试/build、两轴 review、完整 diff 与新增文件审查、证据与状态更新、精确 stage/commit。 | 验证和审查通过，随本记录形成本地提交 |

并行任务按上述文件所有权分工，主 Agent 负责文档、集成与真实运行验证。保留原有 `.gitignore` 修改及 7 个历史 Python worktree；不混入本次提交。

## 关键风险与处理

- 数据库提交与外部清理不具备跨设施事务。保留持久清单、分项状态和预算，验证删除事实不受清理失败影响。
- 外部写入晚到可能发生在清理之后。资源准备必须先登记回收依据，完成后复核并重新安排已删除媒体清理。
- SQL 行锁内不可调用网络。通知与缓存发布在提交后进行，读回和事件发送再次校验有效性。
- 已签 URL 和在途响应不能追溯撤回。保留实测限制，避免把逻辑删除描述为网络立即失效。

## 会话日志与验证

- 用户采用 Q1 并调用 implement 授权开发、端到端验证及当前分支本地 commit。没有其他影响 S1 正确性的未决产品问题。
- 已读取实际 AGENTS、冻结依据及 Skill；使用 tdd 和现有测试接缝，完成后按 code-review 执行规范/需求两轴审查。新检查证据置于 Git 忽略的 `tmp/s1-verification/`，凭证和原始登录响应不提交。

## 实现与模块交接

复用现有 `media_files`，由附加 [V4 迁移](../../server/src/main/resources/db/migration/V4__media_lifecycle.sql) 保存逻辑删除、清理清单、状态、到期时间和生命周期版本。媒体归属、业务 Checkpoint 删除和墓碑在同一事务完成；文件名、源地址、摘要、转写等业务载荷同步清空。内部清单不对 HTTP 序列化。

所有 Checkpoint 写入、修订开始、摘要和独立转写提交先锁媒体行。修订只在该锁后读取 MySQL 和操作目标作用域；缓存、通知和其他网络调用在事务外或提交后执行。结果和摘要继续分事务提交。

外部准备采用持久 reserve、锁外写、finally settle。Redis 投影使用独立提交，避免 `afterCommit` 内的登记加入已完成事务。帧使用 `media/{id}/evidence-frames/{UUID}.jpg`，向量按 mediaId 清理；历史可证明归属的帧精确记录，未知归属保留诊断。资源参数和本地操作入口见 [C-M 持久状态](s1/spec.md#持久状态与外部资源)。

清理按 token 分项领取、记录失败类型和预算；业务删除不等待清理。Redis 清理涵盖目标缓存、转写、反馈、追问、trace 和活动/重试提示；共享 context-owner/completed 提示以 Lua 比较 mediaId 后删除，保护其他媒体。Web/MV3 消费空正文 `media_deleted` 并停止流，404 回查同样清除成果。

## 验证环境与自动化

Windows 原生 JDK 21.0.13、Maven Wrapper、项目本地 Maven 缓存；应用 9090、Vite 5173。复用 Compose 项目 `frameread-java-s0` 的 MySQL 3307、Redis 6379、MinIO 9000、Qdrant 6333 与 RocketMQ。任务专属代理 19000/16333 只对清理调用注入 503，真实后端与真实资源保持连接。未修改共享设施数据或停止 Compose 服务。

| 检查 | 实际结果 | 证据或可复现入口 |
| --- | --- | --- |
| 后端干净全量 test + package | **83 项，0 失败、0 错误、0 跳过**，打包成功，2026-11-20 14:59:50 +08:00。包含 7 项真实 MySQL/Redis 和 1 项真实 MinIO/Qdrant 集成。 | [脱敏构建日志](../../tmp/s1-verification/backend-tests.log)；加载本地环境并设 `S1_MYSQL_INTEGRATION=true` 后，在 `server` 目录执行 `.\mvnw.cmd -s ../runtime/s0-tools/maven-central-settings.xml -Dmaven.repo.local=D:/VScodeProject/FrameRead/runtime/s0-tools/m2 clean package`。 |
| Web test / build | **29/29**；Vite build 成功。 | `client` 中 `npm test`、`npm run build`。 |
| 扩展协议/侧栏回归 | **57/57**；包括删除事件、HTTP404、缓冲晚到完成及释放流。 | `extension` 中 `node --test tests/*.test.js`。 |
| SQL 扫描与锁定位 | 清理扫描使用 `idx_media_cleanup` range；媒体写锁使用 PRIMARY const，测试样本估算各 1 行。该检查不构成大数据性能结论。 | [EXPLAIN 输入](../../tmp/s1-verification/preflight.sql)。 |
| 本地重试脚本 | PowerShell 语法通过；实际 JAR 命令成功输出 `cleanup_retry_scheduled`。 | [本地命令结果](../../tmp/s1-verification/local-cleanup-retry.log)。 |

真实集成分别验证：已提交写入后删除；writer 持锁时 delete 等待；delete 持锁时 writer 重查拒绝；真实 `beginStagedRevision` 等待媒体锁而不反向持 Checkpoint 锁；资源 reservation 和剩余预算跨 worker 保留；耗尽后仅显式重试；真实 `afterCommit` 通过独立连接可见已提交 reservation，迟到 Redis 写最终清空；真实迟到对象 PUT 和向量 upsert 被回收，另一媒体的对象与向量仍可读。测试使用自建媒体和独占 collection，不清库、不调用模型。

## 真实 API、Web 与 MV3

本轮新上传媒体 **40**（删除目标）和 **41**（存活对照），不删除已有 S0/用户媒体。报告、context、摘要、转写和三维向量为明确标识的受控夹具，视频为复用的 55 秒本地样本；本轮没有重新发起付费模型分析。真实模型和四模式主链证据沿用 [S0](s0-execution.md)，不能用本轮夹具替代模型有效性证明。

双账号真实登录后，未登录播放为 401，另一账号的删除/播放为 403。删除前报告读取、播放签发和 Web Markdown 导出成功。Web 实际点击“删除 s1-delete.mp4”并确认后，DELETE 返回 200，本页卡片消失，另一已连接 Web 页清空并显示媒体已删除；SSE curl 连接记录 `event:media_deleted` 与空 `data:`，不含报告或转写正文。

删除后真实 curl 分别核对播放、状态报告、计划、反馈、trace、评估、独立转写状态、MP3 导出、证据检索、分析/转写 SSE、新分析、新转写、追问及重复删除，**15 个入口均为 404**。列表不含 40；41 仍可签发播放。两页刷新后均只保留对照媒体，已删报告未恢复。普通角色管理员重放接口为 403；已删除媒体不派发、不修改台账由 `FailedAnalysisTaskLifecycleTest` 验证，没有临时提升真实账号权限。

真实 Chromium 载入本项目 MV3，侧栏通过真实登录、分析受理冲突和 SSE 连接后端；Web 删除后侧栏清空 result、停止流、回到 ready 并显示“媒体已删除或不可用”。**仅 URL 导入回执使用受控路由夹具**，以既有测试媒体接入当前 S1，不宣称真实平台导入通过。扩展专属 ID 已加入任务启动配置的 `CORS_ALLOWED_ORIGINS`；没有开放通配来源或改产品配置。

已实际查看 [Web 报告](../../tmp/s1-verification/web-report.png)、[远端删除状态](../../tmp/s1-verification/web-remote-deleted.png)、[MV3 删除状态](../../tmp/s1-verification/mv3-deleted.png) 截图；连接状态和刷新截图同目录。Web 控制台保留 favicon 404，以及故意重启期间一次列表 500/加载失败，启动完成后刷新恢复；没有将这些错误报告为零错误。真实 MV3 `pageerror` 为空。网络检查和控制台记录见 [browser-network.log](../../tmp/s1-verification/browser-network.log)、[browser-console.log](../../tmp/s1-verification/browser-console.log)。

## 清理故障、进程重启和本地显式重试

1. 目标 40 的删除事务提交后，在清理扫描前中止应用。数据库为 `deleted=1 / PENDING`，Checkpoint 为 0，业务正文为空，外部对象/帧/向量仍存在；记录见 [before-restart.json](../../tmp/s1-verification/before-restart.json)。
2. 新进程扫描持久待办，MinIO DELETE 与 Qdrant points/delete 被任务代理返回 503。Redis 项独立完成；视频、帧和向量各消耗 5 次后进入 EXHAUSTED，保留异常类型；[故障代理日志](../../tmp/s1-verification/fault-proxy.log)与[耗尽快照](../../tmp/s1-verification/restarted-cleanup.json)可核对。
3. 关闭故障并再次中止、重启应用，仍为 EXHAUSTED、已用 5 次，不因依赖恢复或重启自动清零；[重启快照](../../tmp/s1-verification/exhausted-after-restart.json)。此时删除读写继续失效，41 的对象、帧和向量均存活。
4. 实际执行 `scripts/media-cleanup-retry.ps1 -MediaId 40 -JavaHome <本地 JDK>`。命令只重置未完成清理预算，应用扫描后各以 1 次成功完成，整体 DONE。最终 40 的两个对象消失、向量数 0；41 的两个对象保留、向量数 1。`deleted=1`、Checkpoint 0、摘要/转写为空、失败分析台账数未变化；没有恢复媒体或重投分析。见 [cleanup-done.json](../../tmp/s1-verification/cleanup-done.json)。

**旧预签名实测限制：**对象尚未清理、故障/预算耗尽时，原一小时签名的 Range 请求仍为 **206**；物理清理完成后同一 URL 为 **404**。从删除提交起，新签发接口为 404。不能把数据库删除描述为撤回已经签发的地址、已返回数据或在途响应。

验收完成后，先保存 [资源隔离快照](../../tmp/s1-verification/resources-final.json)，再通过正常删除接口清理本轮对照媒体 41，确认其清理状态 DONE 后移除已空的独占测试 collection `s1_runtime_20261120`。保留 40/41 墓碑和验证证据；[对照清理快照](../../tmp/s1-verification/control-cleanup.json)记录收尾状态，上述 41 存活结论对应清理前的验收时点。

本任务创建的 Web/MV3 浏览器会话、后端、Vite 和故障代理已结束，9090、5173、19000、16333 无监听；共享 Compose 中间件继续运行。

## 审查、问题处理与适用限制

规范轴和需求轴独立审查完整差异及新增文件。已修复修订锁序、历史帧引用丢失、Redis 活动/追问提示遗漏、提交后晚到缓存、摘要缓存遗漏、全局 MinIO 超时影响大视频、帧生命周期异常被降级吞掉和测试构造漏参。最终代码连续两轮完整审查，两轴各 **0 新增发现**。相应修复均由最后一次干净 83 项测试覆盖。

构建曾因运行中的旧 JAR 被 Windows 占用而无法 repackage；停止任务进程后恢复，最终完整 package 成功。MV3 首次登录被缺失扩展 ID 的 CORS 配置拒绝；仅修正任务配置后通过。浏览器刷新恰逢受控停机的列表失败在启动后重新验证成功。这些失败未被计为通过。

本记录证明当前 Windows 环境和现有 S1 写入链的 G-M。未运行 Linux/WSL2 等价验收、真实管理员角色下 HTTP 重放、真实平台 URL 导入、新一轮付费模型分析或大规模吞吐评估；后续 S2～S9 新入口继续消费 C-M 并补各自删除竞态。历史未知归属对象保留诊断，不猜删。S2 默认继续对齐 C-U，S3/S4 独立分支仍按交付计划真实前置推进，本次不自动开始下一阶段。
