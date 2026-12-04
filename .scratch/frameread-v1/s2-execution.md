# S2：分片续传与唯一完成执行记录

初次验收：2026-11-21；提交前复核：2026-11-22，Asia/Shanghai。分支：`wincodex/s2-upload-alignment`，实施基线：`91486761aad1f683b8282f587a92d7dc43df0b66`。用户已确认 Q1～Q7、整体设计并授权 implement。已完成 C-U 1.0、Ticket 01～03 的实现、自动化和本地 Windows 运行验收，2026-11-22 经用户授权形成本地 S2 提交 `3a86e56`；未 push 或合并。原有 `.gitignore` 修改不纳入提交，已有 worktree 保留。

依据：[正式交付计划 S2](delivery-plan.md#delivery-slices)、[C-U 1.0](s2/spec.md)、[对齐及 S1 前置复核](s2-alignment.md)、[ADR 0005](../../docs/adr/0005-persist-upload-sessions-before-media.md)。S3/S4/S6、扩展本地上传和模型执行未纳入本次范围。

## 实现及交接

- 媒体模块通过 `upload_sessions` 管理发布前状态、确认分片、操作资格和资源台账。V5 为 `media_files.upload_id` 建立唯一约束；最终媒体、完成绑定、候选采用与 COMPLETED 同事务提交，读取绑定包含删除墓碑。
- 同索引按实际长度及 SHA-256 固定字节，不同索引继续并行。每次 PUT 使用独占键；对象 I/O、合并文件和缓存操作均不占会话行锁。失效操作不能重新确认或发布。
- 独立上传存储客户端有调用总时限，操作另有租约、心跳及绝对截止。本地合并目录通过 owner 锁隔离进程并回收失去 owner 的文件。重试从确认分片重建。
- 清理先在会话事务中废止资格并 claim，再执行外部删除。预算、退避、未知写入和耗尽原因持久保存；采用原件交给 C-M。未知 PUT 不因删除成功或对象暂不存在而成为 DONE。
- Web 消费稳定业务码和跨域可读的 `X-Upload-State`，完成回查跳过 PUT；冲突停止同片重试，忙碌有界重试，网络/权限/已删错误保留凭据。四入口方法、参数、Bearer 与成功 data 继续兼容。
- [本地切换及重试说明](../../scripts/upload-cutover.md)给出历史盘点、排空旧写入、可信回填与显式重试命令。脚本不启动 HTTP、MQ、调度器或模型；不删除旧 Redis 或未知归属对象。

## 环境、命令与自动化

Windows、PowerShell 7.6.9、JDK 21.0.13；复用项目 Maven wrapper、`runtime/s0-tools/m2` 缓存及 Compose 中的 MySQL 8、Redis、MinIO。应用 `127.0.0.1:9090`，Vite `127.0.0.1:5173`。MinIO 故障代理使用本地 19000 转发至 9000；只向本次独占 uploadId 注入故障。凭据从本地环境文件读取，登录响应和原始探针留在被忽略的 `tmp/s2-verification/`，不进入 Git。

| 检查 | 命令与结果 | 本地证据 |
| --- | --- | --- |
| 后端全量测试 | `./tmp/s2-verification/verify-backend.ps1 -Package -LogName full-backend-final`；109 项，0 失败、0 错误、0 跳过。S1/S2 MySQL 集成开关均启用。 | [测试日志](../../tmp/s2-verification/full-backend-final.log)，Surefire XML 位于 `server/target/surefire-reports/`。 |
| 后端重新打包 | 上述测试后因运行中 jar 被 Windows 占用而 repackage 失败。停止该验收进程后，`./tmp/s2-verification/verify-backend.ps1 -Package -SkipTests -LogName package-after-release` 成功，随后启动新 jar 并重跑完成/墓碑/权限探针。 | [打包日志](../../tmp/s2-verification/package-after-release.log)、[新 jar 启动日志](../../tmp/s2-verification/backend-final.log)。跳过测试的这次打包不另算一次全量测试。 |
| Web 测试及构建 | `client/` 下 `npm.cmd test`：39/39；`npm.cmd run build` 成功。 | [测试](../../tmp/s2-verification/client-tests.log) · [构建](../../tmp/s2-verification/client-build.log)。 |
| 扩展协议回归 | `extension/` 下 `node --test tests/*.test.js`：57/57；扩展源码未改，复用本任务已保存结果。 | [日志](../../tmp/s2-alignment/extension-tests.log)。 |
| 提交前缺陷回归 | 增强现有提交确认丢失集成测试，先断言失败，再验证修复后通过。`complete` 的全部成功出口统一使用户列表缓存失效。 | [修复前](../../tmp/s2-verification/review-red-lost-commit-cache.log) · [修复后](../../tmp/s2-verification/review-green-lost-commit-cache.log)。真实 MySQL，列表缓存使用可控 Redis 替身。 |
| 修复后全量测试与打包 | `./tmp/s2-verification/verify-backend.ps1 -Package -LogName review-full-backend-2026-11-22`；109 项，0 失败、0 错误、0 跳过，package 成功。 | [完整日志](../../tmp/s2-verification/review-full-backend-2026-11-22.log)。日期采用本地 Asia/Shanghai。 |

真实 MySQL 的 11 项上传集成测试覆盖服务重建、并发完成、失效分片、合并接管、关闭/发布/清理交错、未知写入、删除后 PUT 结算、提交确认丢失、墓碑及分片损坏。外部对象在这些并发测试中使用可控替身；真实 MinIO 行为另由下面的运行探针证明。7 项历史切换集成测试核对可信回填、墓碑、归属、唯一性、原子导入、失败重试、超大片与过期元数据。

## 实际 API、数据库与对象验收

每次 `curl.exe` 独立保存响应及头，再用项目 `.venv/Scripts/python.exe` 断言业务码、持久状态和对象字节；辅助入口为 `tmp/s2-verification/invoke-api.ps1`、`runtime.py` 和 `verify-final.py`。

| 场景 | 观察结果及依据 |
| --- | --- |
| 正常、缺片、内容一致性 | 初始化、传片、同片相同重试成功；不同内容 HTTP 409 / 40902，缺片完成 HTTP 409 / 40903；完成与回放返回同一媒体。`chunk-{first,last,repeat,conflict}`、`incomplete`、`complete{,-replay}` 响应及头保留在证据目录。 |
| 字节与缓存丢失 | 隔离删除该夹具的 Redis metadata/parts/receipt 后仍从 MySQL 完成回查；状态 data 为 `[]` 且头为 COMPLETED。实际下载 SHA-256 等于预先拼接字节摘要，见 `binding-evidence.json`、`download.bin`、`expected.sha256`。 |
| 最新 jar 冒烟 | `final-status` HTTP 200，`final-complete` HTTP 200 且媒体 ID 与原 complete 一致，`final-deleted` HTTP 404 / 40400；独立 Python 断言通过。 |
| 缓存修复后的实际接口复核 | 启动修复后 jar，先读取真实列表缓存，再初始化独占会话、传片和完成；`review-list-after` 中新媒体恰好出现一次。历史绑定 `review-complete` 返回原媒体，带 Origin 的 `review-status` 为 `[]` / COMPLETED 且 CORS 可读；删除本轮媒体后 `review-deleted-complete` 为 404 / 40400。第二账号完成请求为 403 / 40300，未登录列表为 401 / 40100。所有响应分别保存并由独立 Python 断言。此探针未注入数据库提交确认丢失，该交错由上表的真实 MySQL 回归证明。 |
| 两账号隔离 | 第二个隔离账号可初始化自己的上传；对第一账号接收中及已完成 uploadId 的 status/chunk/complete 六次请求均 HTTP 403 / 40300。未认证入口返回 401。见 `other-{receiving,completed}-{status,chunk,complete}` 与 `unauthenticated`。 |
| 清理故障、重启、重试 | 对 `a2944cfe-e1b5-4014-94d7-7c932ec4fcf0` 的删除注入实际 503，自动预算到 5 后 EXHAUSTED；重启不重置。解除故障并运行打包的本地 retry 后资源实际删除、状态 DONE。见 `cleanup-started.json`、`cleanup-exhausted.json`、`exhausted-after-restart.json`、`local-cleanup-retry.log`、`cleanup-done.json`。 |
| 迟到真实 PUT | 代理接收分片字节后延迟转发 65 秒，应用存储截止为 2 秒，接口返回 500。仅将独占夹具设为到期后，5 次删除发生时对象不存在，状态仍 UNKNOWN / EXHAUSTED；随后真实远端 PUT 生成对象，台账仍未报 DONE，也未确认分片。`unknown-before-late-put.json` 与 `unknown-after-late-put.json` 的对象数分别为 0、1，`runtime.py assert-unknown` 通过。 |
| 配置预算修复 | 自审发现本地 CLI 最初总按默认 5 选择耗尽项，已增加 `-MaxAttempts` 与边界测试。停止应用后，把上述独占未知夹具的预算设为 3，仅作为选择阈值夹具；打包命令 `upload-cleanup-retry.ps1 -UploadId <fixture> -MaxAttempts 3` 返回 resources=1。随后断言 attempts=0、CLOSED、UNKNOWN、cleanupDone=false，另一个会话和采用原件保持不变。见 `local-cleanup-retry-three.log`、`cleanup-budget-three-reset.json`。这不宣称完整重跑了一次 3 预算部署。 |
| 最后资源核对 | `final-runtime.json`：原完成会话保留 1 个采用原件；故障关闭会话 0 对象且 DONE；对照会话 RECEIVING / ACTIVE 且保留 1 片。显式重试后的未知夹具对象已删除，但仍 UNKNOWN / EXHAUSTED、cleanupDone=false、预算 5；不能从空对象推断远端结算。 |

扫描实际 `EXPLAIN ANALYZE` 使用覆盖范围索引 `idx_upload_scan`；本次小夹具下到期 0 行、Limit 实际耗时约 0.374ms。会话主键与媒体唯一绑定各定位 1 行，见 [计划输出](../../tmp/s2-verification/upload-query-plans.log)。这仅核对索引和扫描范围，不代表规模性能。

## 浏览器操作验收

实际 Chromium 页面选择文件、提交、刷新、继续上传及删除；未直接替换应用内部状态。Playwright routing 只用于标明的网络故障注入。截图已实际查看，上传成功后的 Agent 面板不触发分析；测试视频用于传输验证，不以其播放器加载状态证明视频解码能力。

| 操作路径 | 预期及实际结果 | 截图 |
| --- | --- | --- |
| 选择文件 → 上传中网络故障 → 刷新 → 同文件继续 | 保存 uploadId，回查已确认索引，补缺片并进入成功视图。 | [中断](../../tmp/s2-verification/web-interrupted.png) · [恢复](../../tmp/s2-verification/web-resumed.png) |
| 服务端完成后丢响应 → 同文件继续 | uploadId `321e0ac4-c84b-4535-9886-12a99cfbc31a`，媒体 113；只发送 status、complete 和 list，无 init/PUT；返回原媒体后清除凭据。 | [丢响应](../../tmp/s2-verification/web-lost-completion.png) · [回查成功](../../tmp/s2-verification/web-completion-replayed.png) |
| 同片冲突 | 先通过真实后端确认不同字节，原分片收到真实 40902，只发送该片一次，错误可见且凭据保留。 | [冲突](../../tmp/s2-verification/web-chunk-conflict.png) |
| 完成忙碌 | 在真实完成后注入一次 40901 响应；Web 用同一 uploadId 再次 complete 成功，媒体 114，没有重复初始化或传片。真实并发忙碌由 MySQL 屏障测试另证。 | [忙碌后成功](../../tmp/s2-verification/web-busy-replayed.png) |
| 丢完成响应 → 删除媒体 → 同文件继续 | uploadId `81f9eeb7-e3a8-4466-907e-8eea20e26cad`；实际点击删除并确认。继续只发送 status，真实 40400；保留凭据，无 init/PUT/complete，没有复活媒体。 | [已删重试](../../tmp/s2-verification/web-deleted-retry.png) |
| 跨域完成头 | 页面 origin 5173 直接请求后端 9090，JS 可读取 COMPLETED，HTTP 200 / code 0 / indexes=[]。 | CORS 和头断言通过，另见 `final-status.headers`。 |

[控制台记录](../../tmp/s2-verification/browser-console.log)含预期的故障网络错误、409 和已删 404；登录前 401 与既有 favicon 404 单列，不宣称控制台零错误。未发现本次改动造成的额外 JS 异常。浏览器 harness 位于 `tmp/s2-verification/browser-{lost-completion,conflict,busy,deleted}.js`。

## 历史切换、审查与限制

打包命令于 `2026-11-21T12:43:13Z` 重新 inventory，`12:43:38Z` 执行空 apply，均为 legacyKeys=0、metadataSnapshots=0、rejected=0、redisModified=false。早先 2 组可信回执的对齐快照已过时，不能作为切换结果。没有非空真实 MinIO 历史迁移；非空路径由真实 MySQL + 对象替身的 7 项测试证明，证据见[切换说明](../../scripts/upload-cutover.md#local-validation-evidence)。

自审覆盖全部 tracked diff 和新增业务、测试、SQL、脚本与文档。此前修复了已确认分片完整性、删除与 PUT 结算交错、本地重试预算传递等问题；提交前复核又发现提交确认丢失的成功回查遗漏列表缓存失效，已增强既有测试并修复，随后重新完成两轮完整审查，无新增发现。41 个交付文件的本地链接、两份运维脚本语法、Surefire 汇总和 `git diff --check` 通过，覆盖及证据见[执行计划](s2/task_plan.md)。独立代理确认缓存修复及断言有效，事务、租约、清理、对象隔离和切换复核无新增明确阻断问题；该代理没有运行测试或完成全范围两轮审查。其他模型授权 403 或无有效内容的调用均未计为通过。

本轮结束时已关闭任务浏览器、Java/Vite 及两个故障代理进程，9090/5173/19000 不再监听，故障控制已归零；Compose 依赖和隔离夹具保留。`run-backend.ps1` 仍是使用 19000 代理的验收辅助入口，夹具媒体地址也使用该端点；重放原始探针须按同一验收环境启动代理，不能据此改变正式 MinIO 部署配置。

未验证 Linux 等价性、约 2GiB 全量传输、规模吞吐或非空真实存量切换；410 片及 5MiB 边界有自动化检查，不能替代最大文件运行证据。S2 本轮通过范围为上述 Windows 本地业务与故障路径，完整 V1 仍依赖后续阶段。
