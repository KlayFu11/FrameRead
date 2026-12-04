# S6 分析协调与同作用域四模式报告执行记录

日期：2026-11-24，Asia/Shanghai。实现分支 `wincodex/feat-s6-durable-analysis`，基线 `0dbf3f9`。范围以[已确认设计](s6-alignment.md)、[C-A 模块规格](s6/spec.md)及[正式交付计划](delivery-plan.md)为准。实现和自动化测试已完成；本机真实依赖运行验收见下文，真实模型供应方与独立 Linux 部署不在本轮范围。

## 实现

- 新作用域统一编码为 `v2:<MODE>:<SHA-256(goal)>`，媒体分区键为 `work:v2:<MODE>:<digest>`；持久载荷保留完整目标。旧键只在能唯一证明目标、模式和作用域时读取，修订或新执行开始后写入抑制标记阻断旧结果回源。
- `AnalysisWorkService` 成为统一工作记录：受理动作、确认阶段、首次领取 5 分钟、恢复期限 6 小时、执行租约 120 秒/30 秒续租、输入指纹、累计预算、投影版本和媒体内完成序号。MQ 协议版本 2 携带媒体、目标、模式、动作、受理与失败关联；3 秒同步发送窗口，发送未知返回 500 待确认而非伪造失败。
- 计划、Executor 草稿和 Critic 快照保存受理、执行代次与输入指纹；恢复只复用同受理（或可证明的原受理）且同输入的已提交阶段，失权执行无法写回。结果 Checkpoint、完成标记和摘要候选在同一短事务提交，摘要由 `SummaryProjectionService` 按媒体内序号在提交后独立应用，持续失败保留诊断、退避和待同步候选。
- 状态与 SSE 共用持久投影：五种公开状态、`stage`、可空 `dispatchDeadline`、`reason` 和单调 `version`；活动优先，未领取过期返回 `ANALYSIS_DISPATCH_EXPIRED`，有旧报告时恢复 `COMPLETED`。Redis 通知只提示回读，SSE 首订阅先注册再取初始投影，旧通知不会回退状态。
- `GET /analysis/analysis-scopes` 提供经过归属校验的目标目录，包含规范目标、实际模式、状态和 `resultReadable`。Web 按目录接续，扩展按已保存的导入线索回查。扩展在发送前保存具体作用域，响应丢失后先回读原工作。
- 四模式和 AUTO 通过既有 `ModeRouter` 在提交前固定实际模式；预算配置在受理时冻结，重试沿用；Embedding 在响应后超时仍结算已知/未知用量。
- 新增 Flyway V8（失败台账 `admission_id`）和 V9（媒体摘要候选、应用序号、退避与诊断字段及到期索引）。

## 自动化证据

使用项目 JDK 21（`runtime/s0-tools/java-node`）、Maven 3.9.12 和已有本地依赖缓存。真实依赖开关沿 S1～S5 并增加 `S6_MYSQL_INTEGRATION=true`。

| 检查 | 实际结果 |
| --- | --- |
| 后端回归与打包 | `S6_MYSQL_INTEGRATION=true` 下运行 `tmp/s5-final-regression.ps1`，启用既有 S1～S5 真实依赖与源码运行镜像用例，Flyway 校验至版本 9。首次回归 315 项通过。审查修复后的全量回归 319 项，318 项通过，1 项 S3 跨 JVM 测试的计数受到共库验收服务的定时清理影响。暂停服务后隔离复跑该项通过，Maven `package` 成功。 |
| 真实依赖集成 | 覆盖 MySQL 作用域目录、失败台账、检索快照、媒体生命周期、来源及续传。`FixedMaterialFlowIntegrationTest` 验证真实 MySQL/Redis/MinIO/FFmpeg，字幕/ASR/OCR 使用计数替身。 |
| 前端 | `node --test src/*.test.js` 47 项通过，`node node_modules/vite/bin/vite.js build` 成功。 |
| 扩展 | `node --test tests/*.test.js` 74 项通过，含提交响应丢失后用原实际模式回查的回归。 |
| 审查修复 | 摘要投影补写、SSE 版本过滤与媒体有效性、执行代次、预算冻结、旧键证明等聚焦用例通过。 |

## 本机运行验收

2026-11-24，Windows 11，JDK 21，真实 MySQL 8、Redis、MinIO、RocketMQ、Qdrant；LLM/ASR/Embedding 使用本地可计数替身（`127.0.0.1:19095`），不是真实供应方。服务 API `127.0.0.1:9090`，媒体为 5 分钟合成夹具，模型替身与请求产物位于忽略目录 `tmp/s6-verification/`。

| 检查 | 实际结果 |
| --- | --- |
| 四模式提交 | GENERAL/LEARNING/REVIEW/CREATION 均返回 202；活动冲突返回 409 `ANALYSIS_ACTIVE`；SSE 依次收到 QUEUED、CONSUMING、VIDEO_CONTEXT、AGENT_LOOP、PLAN_COMPLETED、EXECUTOR_STARTED/COMPLETED、CRITIC_STARTED/PASSED 和终态。 |
| 报告结构 | 四模式均返回 `S6 本地模型验收报告`；LEARNING 含知识点大纲/重点难点/自测题/易错点，REVIEW 含逻辑漏洞/夸大表述/遗漏点/存疑结论，CREATION 含爆点片段/备选标题/简介文案/口播脚本要点。 |
| 状态与目录 | 状态回读为 `COMPLETED` 且 `version` 单调；目录按媒体返回各作用域的目标、实际模式和 `resultReadable=true`。 |
| AUTO | `/analysis/route` 返回具体模式；以该模式提交后完成，未重新路由。 |
| 修订 | 首轮触发用户限流。收尾以独立本地夹具账号提交 GENERAL 并修订到新目标，两次均 202 后完成，目录保留两个可读报告。修订原子应用、旧计划清理与重复开始由集成测试覆盖。 |
| 只读重开 | 收尾单独采集状态/目录读取前后的模型计数，两次均为 20。Web 刷新重开后选择原作用域并导出，分析 POST 仍为刷新前的两次。 |
| 摘要投影 | 收尾直接核查 MySQL，`ai_summary` 有值，应用序号为 2，待同步序号清空，尝试次数归零。`SummaryProjectionServiceTest` 覆盖退避、过时保护和终态诊断。 |
| 删除 | 收尾删除首轮夹具和本轮夹具，均为 200。本轮媒体状态随后返回 404，媒体列表不再包含它。资源异步回收覆盖见既有自动化证据。 |
| 协议切换探针 | 最终构建运行后，向本机 S6 RocketMQ 主题发送一条协议 1 的独立夹具。Broker 返回 `SEND_OK`，消费者记录 `video_analysis_unsupported_protocol`。不领取工作由消费者测试覆盖。 |
| Web 与扩展 | Playwright 通过真实 Web 和本机 API 完成登录、分片上传、GENERAL 和 LEARNING 提交、刷新选中原报告及 Markdown 导出，核查桌面、窄视口截图。Chrome 加载未打包 MV3，用 HTTP 夹具验证待确认到期和只读重开，分析 POST 计数为 1。 |

首轮模型替身计数为 5 次 Planner/Executor/Critic（四模式 + AUTO）、1 次 MODE_ROUTER、2 次 ChunkSummary、7 次 Embedding 和 6 次 ASR。收尾脚本 `verify-s6-finalize.sh` 对最终构建复跑，21 项断言全通过，其中比较了修订前后的原报告正文。脱敏运行日志、计数和浏览器截图保存在 `tmp/s6-verification/` 下的 `closeout-*.log`、`api-closeout-final.log`、`final-run.*`、`web-runtime-reopened*.png` 和 `extension-fixture-*.png`。

## 审查发现与修复

- SSE 的投影版本过滤曾早于媒体有效性回查，删除通知可能被旧版本事件吞掉；调整为始终先核对媒体有效性，再按版本过滤。
- 完成路径曾在摘要投影之外直接写 `ai_summary`，可能让旧作用域覆盖新摘要；改为只回填空转写，媒体摘要统一由带媒体内序号的投影应用。
- 摘要投影测试夹具缺少待同步作用域，且以精确 Markdown 断言替身返回值；按真实投影语义修正夹具。
- 扩展的 AUTO 分析响应丢失后，重开曾按原模式重复提交。复现后将具体作用域和待回查状态在 POST 前保存，重开只回读原作用域。已明确失败或尚未开始的工作允许用户随后显式再提交。
- 失败主题发送异常时，消费者曾在台账已写入后直接确认原消息。当前受理持久保存发布确认，Broker 重投只补发通知。旧协议版本单独记录诊断，无领取副作用。
- 摘要补写曾持续扫描已经被新代次取代的候选。扫描发现完成序号失效时清理该候选，保留已应用摘要及失效原因。
- 运行验收早期发现 Windows 命令行参数编码与 `python3` 存根问题，验收脚本改用 UTF-8 文件和可用解释器；不属于业务实现缺陷。
- Web 首轮脚本在目录初次加载结束前填目标，提交记录留了默认值。复跑等待目录加载结束并核对两次 POST 的实际目标和模式，再刷新选择原报告。

## 限制

- LLM/ASR/Embedding 为本地计数替身，不能证明真实模型质量、真实语义贡献或完整 G-A；真实长视频和真实供应方仍未签收。
- MQ 发送未知、首次领取过期和租约接管通过注入时钟/替身与真实 MySQL 集成测试验证，未在本轮停止 Broker 或等待真实 6 小时期限。
- 旧生产者/消费者在途清单：仓库当前无独立旧版本部署；协议版本 2 对缺少可核实受理的旧消息返回授权拒绝并记录诊断，未执行真实维护窗口切换。
- 独立 Linux 部署、扩展连接真实后端的公网导入，以及本轮删除后 MinIO/Qdrant 的最终异步回收仍待补充运行证据。
