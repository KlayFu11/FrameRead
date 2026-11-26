# S9 执行记录：跨媒体同源材料与报告复用

2026-11-26 已实现 S9 并验证本机复用主链。范围见[正式交付计划 S9](delivery-plan.md#delivery-slices)，契约见[模块 SPEC](s9/spec.md)，设计依据见[对齐记录](s9-alignment.md)。

## 实现范围

- 新增 `ReuseCandidateService`：Redis 候选提示按用户与匹配键分域，7 天有效期、每键最多 8 个，登记时建立媒体反向索引；删除提交后失效。Redis 不可用只降级为正常处理。
- 新增 `FixedMaterialReuseService`、`FixedMaterialReuseIdentity`：同用户、同 `sourceSha256` 的文本独立复用与整份材料匹配；文本处理条件、ASR 完整性和规则版本逐项核验。
- `FixedMaterialStore` 增加 `copyFrames`：在目标独占 attempt 前缀复制实际帧对象并逐对象核对 SHA-256；源消失时抛出 `REUSE_SOURCE_GONE`，放弃候选并本地重建。
- `VideoContextService` 先预查候选，再并行选源与画面处理；有整包提示时仅等待本次选源（默认 5 秒），命中复制，失配/到界本地处理。文本候选在 ASR 前判断。
- `AnalysisWorkService` 增加受理路径（`LOCAL` / `REPORT_REUSE`）和完成资格（输入指纹、内容键、实际动作、Agent 规则版本）；修订应用时清除资格。`ReportReuseService` 在同一读取快照核验源报告，命中后经目标完成事务写入结果、完成身份和摘要序号。
- `RetrievalSnapshotService` 复用同指纹、同派生版本的已发布块摘要、关键词和可验证向量；目标原始证据从目标上下文重建，缺少摘要来源的旧块按待补齐处理。
- `ModeRegistry` 提供由流程版本和全部模式配置计算的分析规则兼容版本。

## 提交前修复

- 报告复用在固定材料发布后回读目标媒体，在一致读取中校验属主、来源摘要、已知分 P 或成员和源报告资格。报告提交失败后重投遇到失效候选时，持久切入本地分析。
- 整份材料及派生候选校验实际输入身份，字幕匹配包含实际采用的轨道。复制已核验的字幕时保留轨道信息及本次选轨记录。转写候选要求有可用文本及完整分片，保留供应方默认模型的兼容行为。
- 帧复制分别处理明确源缺失、已写入但核验失败、目标写入或结算回执未知和构建失权。已知失败可本地重建；未知回执保留候选清理义务并进入有界重试。
- 候选核验与本次选源共用等待窗口。到达期限后本地画面处理可继续，迟到的候选读不进入对象复制。

## 自动化验证

- 最终后端回归发现 440 项，406 项通过，34 项环境门控用例跳过。启用了 S1、S4、S5、S6、S8 相关的本机集成测试，命令及结果见 `tmp/s9-verification/build.ps1 -DatabaseIntegration` 和 `backend-final.log`。
- Web：54 项通过，`vite build` 成功。
- 扩展：75 项通过。
- S9 回归覆盖候选 TTL/上限、Redis 不可用、删除失效、同用户与摘要隔离、已知分 P 和轨道冲突、ASR 完整性、候选等待超时、复制写入与核验失败的不同结算、报告完成资格及检索旧快照待补齐。

## 本机运行验收

首次记录使用 Windows 11 与 Docker Desktop，依赖为真实 MySQL 8.0、Redis 7.4、MinIO、RocketMQ 5.3.4、Qdrant 1.18.2，使用本机配置的 ASR 和 LLM。样本为 `tmp/s0-preflight/s0-api-first-55s.mp4`。

| 场景 | 预期 | 实际 |
| --- | --- | --- |
| 首次导入与分析（媒体 A1=1592） | 本地选源、ASR/OCR、检索与 Agent 完成 | 完成；`VIDEO_CONTEXT` 13.2s，2 轮 Agent，调用账本 7 条模型调用 |
| 同用户再次导入同文件（A2=1593） | 整份材料复制，ASR/OCR/Agent 调用为零；报告命中 | 完成；`VIDEO_CONTEXT` 1.06s，`analysis_report_reused mediaId=1593 sourceMediaId=1592`，调用账本 0 条；两媒体固定指纹同为 `77c3ffdf…`，目标帧对象位于 `media/1593/evidence-frames/` |
| 跨用户导入同文件（B1=1594） | 不复用，走正常处理 | 完成；`VIDEO_CONTEXT` 11.3s，2 轮 Agent，调用账本 7 条，无复用日志 |
| 删除源 A1 | A2 固定材料与报告仍可读，证据检索可用 | `analysis-status` 仍为 `COMPLETED` 并返回报告正文；`evidence-search` 返回 200 与 ASR/OCR 命中；Redis 中 A1 从 `reuse:materials` 与 `reuse:media` 移除 |
| 第三份媒体 A3=1595 | 采用 A2 的独立副本 | 完成；`VIDEO_CONTEXT` 1.02s，`analysis_report_reused mediaId=1595 sourceMediaId=1593`，调用账本 0 条 |
| Web 报告与检索 | 报告重开、时间戳定位、证据降级检索 | 登录用户 A 打开 A2，分析记录显示“通用 · S9 reuse acceptance · 已完成”，报告正文与时间戳链接正常；证据检索返回“同源关键词/OCR 降级”命中；仅有 favicon 404，无业务错误。截图见 [s9-web-reused-report.png](s9-web-reused-report.png) |

补充证据：A2 的受理记录 `route=REPORT_REUSE`、`resultAction=START_ANALYSIS`、完成身份、源输入指纹、内容键与 `resultRuleVersion=agent-flow-v1:908e22fc…` 均持久保存；修订排队期间旧普通报告保留资格，修订应用时清除（单测覆盖）。

### 提交前最终构建复验

使用同一 Windows 依赖和样本。ASR、LLM、Embedding 均为回环地址上的可计数替身。构建 SHA-256 为 `db0f4fa6cc0edca93ea1afc3b0719f6faadd907a537a9c2ff8f7685f788a2288`，HTTP 和 JPEG 证据保存在 `tmp/s9-verification/r1126f/`。

| 场景 | 实际结果 |
| --- | --- |
| 同账户重复上传 | 源 `1652` 使用 `LOCAL` 且有模型账本。目标 `1653` 使用 `REPORT_REUSE` 且模型账本为零，报告内容相同、完成身份不同。两媒体帧对象互不引用，通过 API 读到相同 JPEG 字节。 |
| 跨账户同文件 | `1654` 使用 `LOCAL` 且有模型调用。其账户读取 `1653` 的帧被拒绝。 |
| 同目标媒体换分析目标 | `1653` 进入本地分析，采用 `1652` 已确认的派生向量，向真实 Qdrant 发布独立代次。文档向量逐项相同，计数替身显示对应文档输入没有再次调用 Embedding。 |
| 删源与再次采用 | 删除 `1652` 后其状态不可读，`1653` 的报告完成身份和帧字节保持可读。`1664` 再次命中且模型调用为零。删除 `1664` 后，其来源 `1653` 的报告和 MinIO 帧仍可读。 |

## 限制与未验证项

- 未验证真实平台字幕跨来源复用（需要可公开访问的双平台样本）；本机样本为本地文件，文本来源为 ASR，`SUBTITLE` 等价判断与平台字幕枚举由单测覆盖。
- 最终构建已验证真实 Qdrant 派生复用，Embedding 供应方使用计数替身。最终修复后的真实 ASR、LLM、Embedding 供应方未重跑。
- 未验证真实 MV3 扩展交互；扩展无 S9 代码改动，75 项自动化回归通过，完整双端合验归 S10。
- 未执行独立 Linux 部署复现；S12 统一复跑。
