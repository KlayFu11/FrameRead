# 02：核对已保存结果并回收未采用资源

Type: task
Status: resolved
Implementation: implemented
Automation: passed
Runtime: passed; process-recovery fault seams, eight real-media restarts and deletion cleanup verified
Slice: S3
Blocked by: none
Contract: C-S 1.0 §1～2、4～6；C-M 1.0；与 01 共享已冻结发布契约，合验消费 01 产物。
Trace: R3-01、R3-03、R3-10～R3-14；A3-01、A3-06、A3-18～A3-20。

行为：单媒体来源概览受归属及墓碑约束，保留本地/历史兼容。准备失效/重启只核对和有限清理，不补下载发布；确认不明先读绑定，迟到 PUT 不虚假结算。

可失败验收：提交确认丢失只返回绑定或依赖失败，不二次创建；删除不复活；未采用结算资源回收，PUBLISHED 原件受保护；进程未退出和未知 PUT 保留责任/名额；5 次跨重启预算及受控重开不恢复业务资格；两个账号及删除后的来源访问拒绝，安全字段/体积有界、列表兼容。

测试入口：真实 MySQL/MinIO 发布和清理接缝、`GET /media/source`、故障/重启运行。替身只能证明对应故障时序，不能冒充真实远端已结算。

## Comments

- 2026-11-22：已领取，与 01 独立公共面并行，合验须完整贯通。
- 2026-11-22：归属、删除、唯一绑定、真实 MySQL/MinIO 和迟到 SDK/HTTP 接缝通过；完整跨进程重启/远端未知写入运行出口仍未齐全，保留 claimed。见 [执行记录](../../s3-execution.md)。
- 2026-11-22：补齐独立 JVM 强杀和恢复 4 项：存活 owner 不释放名额、死亡后只清理、UNKNOWN 对象与五次预算跨两个恢复 JVM 保留、已采用绑定保留、删除墓碑不复活。真实数据库和 MinIO，准备状态为明确故障注入，恢复路径禁止 resolve/download。未以此声称真实远端未知写入已结算；合验仍等待 01 的真实平台出口。
- 2026-11-22：真实公网保存的 4 个媒体跨后端重启仍保留 PUBLISHED/DONE 绑定；通用和 YouTube 来源及对象摘要不变。本轮 6 个媒体通过归属 API 删除，来源均 404、列表不可见、墓碑及媒体清理 DONE；抽查的 3 个先前签名对象 URL 实际 404。未发布的 7 个测试准备记录均 CLOSED/DONE，没有半发布媒体。证据见 [执行记录](../../s3-execution.md)。

## Answer

真实 MySQL/MinIO、4 项跨 JVM 强杀/恢复和未知写入接缝通过。最终 8 个真实媒体跨后端重启后来源逐字段不变、对象摘要一致，发布绑定 PUBLISHED/DONE 且不占活动名额。归属 API 删除后，8 个来源及先前签名对象均 404，两账号列表不再可见，新增来源 payload 清空、墓碑清理 DONE；17 条未发布准备记录 CLOSED/DONE，无活动责任或未完成关闭记录。未知 PUT 仍按契约保留责任，不用 stat/DELETE 猜结算。证据见[执行记录](../../s3-execution.md)。
