# S7 报告续用、追问、反馈与修订执行记录

日期：2026-11-24，Asia/Shanghai。实现分支 `wincodex/feat-s7-report-interactions`，基线 `b7ea680`。范围以[已确认 Q1～Q8](s7-alignment.md#已确认决定)、[C-I 1.0](s7/spec.md)及[正式交付计划](delivery-plan.md)为准。实现、自动化测试与本机运行验收已完成；真实平台/模型与完整 A3-09 不在本轮范围。

## 实现

- 材料预检统一在 `AiService.requireMaterialContext` 收口：固定材料或旧 context 可读为就绪；确认缺失按有无报告返回重新导入提示（`SOURCE_CONTEXT_UNAVAILABLE`）或上下文未就绪；其余依赖异常返回 `503 MATERIAL_CHECK_UNAVAILABLE`。追问、检索、修订受理与 Worker 重置修订作用域前都经过该入口；报告回读与导出不经过。
- 报告完成身份保存在目标工作记录 `completionId`，在结果与完成标记同事务提交时生成；修订与失败重放受理继承原身份，直到下一次完成。`TaskStatus` 与 `TaskEvent` 增加可空 `completionId`，`version` 仍只表示进度排序。
- 新增 `AnalysisInteractionService` 承担追问协调：媒体归属校验后成对读取当前报告与完成身份、核对客户端所见身份、材料预检、读取对话、再消耗 AI 配额并调用模型。模型调用前不通过即返回 `409 REPORT_CHANGED` 或 `503 FOLLOW_UP_HISTORY_UNAVAILABLE`。
- 新增 `ConversationStore`，对话按 `(mediaId, 作用域摘要, 完成身份)` 使用 Redis ZSET 保存，每条记录带服务器写入时间与服务端生成的身份；读写先按写入时间剔除过期记录，再保留每组最近 10 轮、7 天。旧版明文列表不再读写，按原 TTL 到期。
- 追问回答由 `AgentLoopService.answerFollowUp` 的独立入口生成，输入为已核实上下文、正式报告、最近对话与同源检索证据，提示词要求区分视频证据、推断与片外补充并使用 `[分:秒]`。追问只写对话，不触碰结果 Checkpoint、摘要或媒体正文。答案已生成而对话写入未确认时，成功响应保留答案并返回 `reason=FOLLOW_UP_HISTORY_UNSAVED`。
- 普通反馈改为服务器写入时间的 Redis ZSET 记录，写入失败不返回成功；读取合并存量 LIST 与新版记录，逐条按 `createdAt` 剔除过期并共用每媒体 200 条上限。处于受理事务内时只登记提交后投影，避免嵌套媒体行锁，投影失败保留诊断。
- 修订受理在 `admit` 事务内拿到受理 ID 后暂存计划，`RevisionCheckpoint` 同时保存受理 ID、原作用域目标/模式与有效修订作用域；修订反馈为最佳努力投影。Worker 按领取的受理核对暂存记录，不属于当前受理或可证明原受理的修订拒绝应用；已应用修订在重投时直接继承。`agent-revise` 增加可选 `completionId`，在投递前与受理事务内各核对一次，不一致返回 `409 REPORT_CHANGED`；202 与活动 409 在 `data` 返回有效作用域，Web 据此回查订阅。目标改变时原作用域报告保持可读，仅有效修订作用域被重置。
- 追问的报告与完成身份在同一个只读快照内成对读取，避免并发完成时一新一旧。媒体删除的运行时清理补充 `agent:feedback:v2:` 与 `followup:history:v2:` 键。
- Web 分别保存与渲染报告正文和问答：追问答案进入独立问答区，导出/复制只使用正式报告正文；追问与修订携带 `completionId`，`FOLLOW_UP_HISTORY_UNSAVED` 展示保存提示，`REPORT_CHANGED` 提示刷新并保留原报告。扩展不新增入口。
- `AiService` 移除迁移到追问协调与对话存储后的 Redis/Redisson/模型依赖及旧追问实现。

## 自动化证据

JDK 21、Maven 3.9.12、本地依赖缓存，离线运行。

| 检查 | 实际结果 |
| --- | --- |
| 后端全量 | `mvn test`：346 项通过，0 失败，62 项环境门禁跳过（S1～S6 真实依赖用例）。 |
| 新增/修改单测 | `ConversationStoreTest`（分组、逐条到期、读写故障）、`AnalysisInteractionServiceTest`（身份、历史、材料、保存失败、迟到归属）、`AnalysisWorkServiceTest`（受理 ID、完成身份继承与更新、受理事务内复核报告身份、修订应用幂等）、`AgentCheckpointServiceTest`（反馈服务器时间/合并上限/写入确认/事务后投影、修订受理绑定）、`AnalysisDispatchServiceTest`（过期身份拒绝且不投递）、`AnalysisStatusServiceTest`（完成身份投影）、`AgentLoopFollowUpTest`（证据与片外标注）、`AiFixedMaterialFlowTest`（缺失/依赖故障分类，含真实包装阶段）、`MediaRuntimeCleanupHandlerTest`（新旧反馈与对话键清理）、`AnalysisControllerTest`（修订响应携带有效作用域）。 |
| 前端 | `node --test src/*.test.js` 53 项通过；`vite build` 成功。新增 6 项覆盖身份携带、问答分离、未保存提示、`REPORT_CHANGED`、新完成清空对话与有效作用域接续。 |

## 本机运行验收

2026-11-24，Windows 11，真实 MySQL 8、Redis、MinIO、RocketMQ、Qdrant；LLM/ASR/Embedding 使用本地计数替身（`127.0.0.1:19095`），不是真实供应方。S7 构建运行于 `127.0.0.1:9091`，媒体为 5 分钟合成夹具，证据与脚本位于忽略目录 `tmp/s7-verification/`。

| 检查 | 实际结果 |
| --- | --- |
| API 与交互 | `verify-s7.sh` 35 项断言全部通过：完成身份生成；带身份追问 200 且正文、身份、结果 Checkpoint 摘要不变；过期身份追问 409 `REPORT_CHANGED` 且模型调用数不变；反馈写入确认且 `createdAt` 为服务器时间；过期身份修订 409 且零模型调用；有效身份修订 202，新作用域完成并产生新身份，原报告与身份保持可读；修订后用原身份追问仍 200，用旧身份追问新作用域 409；删除后追问与反馈均 404。 |
| 持久与临时状态 | 两次成功追问形成 2 条带身份与写入时间的 Redis 对话记录；反馈 ZSET 含 2 条普通反馈与 1 条修订投影；旧版反馈/对话键均未写入。 |
| Web | Playwright 通过真实页面登录、上传、GENERAL 分析、追问与 Markdown 导出：追问请求携带与状态一致的 `completionId`，问答渲染在独立区块且报告正文不变，导出文件不包含追问问题或答案；桌面 1280×900 与 390×844 截图见 `web-follow-up*.png`，无页面异常。 |

## 审查发现与修复

- 修订受理事务内同步写反馈会与受理持有的媒体行锁嵌套，运行时出现 `Lock wait timeout`。改为事务内只登记提交后投影，提交后写入失败保留诊断；普通反馈无事务时仍同步写入并返回确认。
- 材料预检把所有 `SOURCE_MATERIALS_UNAVAILABLE` 都当作确认缺失。改为按存储层保留的失败阶段区分：清单/快照/帧读取失败按依赖暂不可用返回 `503`，结构不匹配或清单缺失才返回重新导入提示。
- 修订的报告身份最初只在受理前核对。补充在受理事务内按原作用域复核，防止核对与受理之间新完成；对应 `ExpectedReport` 与单测。
- 追问的报告与完成身份原为先读报告再读身份。改为 `loadReportView` 在只读事务快照内成对读取。
- 媒体运行时清理未覆盖 `agent:feedback:v2:` 与 `followup:history:v2:`；补齐并加单测。
- 修订响应未按 SPEC 在 `data` 返回有效作用域，Web 也未消费；补充服务端作用域载荷与前端接续，目标未改变时行为不变。
- 修订暂存记录的原作用域字段此前只写不读；在受理不匹配诊断中输出，供 S8 恢复原动作核对。
- 首次运行验收脚本用命令行参数传递中文目标，Windows argv 编码导致追问按不同目标核对完成身份。应用侧按预期返回 `409`；脚本改用 UTF-8 文件传参后通过，属于验收脚本问题。
- Web 验收脚本在分析目录首次加载结束前填目标，实际提交了默认目标；改为等待目录响应后再填写并核对输入值。
- 反馈读写的内存 ZSET 替身最初忽略 key，名次裁剪跨分组生效；改为按 key 独立。

## 限制

- LLM/ASR/Embedding 为本地计数替身，不能证明真实模型的证据标注质量或片外区分效果；完整 A3-09 仍需 S3 的 G-S 与双平台真实采用字幕样本。
- Redis 历史读故障、写确认丢失与反馈写失败通过单元测试注入验证；本轮未停止共享 Redis 容器做真实故障注入。
- 媒体删除后的 Redis 键清理由单测覆盖；本机运行验证期间 9090 端口仍运行旧的 S6 验证实例并共享 MySQL 清理轮询，删除清理被旧实例抢先标记完成，未能用本机 Redis 单独证明新键回收。
- `FOLLOW_UP_HISTORY_UNSAVED` 与 `REPORT_CHANGED` 的页面提示由自动化断言覆盖，真实用户对提示文案与刷新体验的反馈尚未收集。
