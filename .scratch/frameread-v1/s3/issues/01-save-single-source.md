# 01：保存经成员核对的单视频

Type: task
Status: claimed
Implementation: implemented
Automation: passed
Runtime: partial; E1 and real platform download pending
Slice: S3
Blocked by: none
Contract: C-S 1.0 §1～3、5～6；C-M 1.0；真实获取出口依赖交付计划 E1。
Trace: R3-01、R3-03、R3-10、R3-12～R3-14；A3-03～A3-06、A3-18～A3-20。

行为：同步 URL 导入先确认单成员，再经受控入口下载并核对实际条目。事务外写对象，短事务一次发布媒体、安全来源及实际字节 SHA-256；成功保留 MediaSummary、失效列表缓存，不自动分析。

可失败验收：BV/av/b23 的默认/指定 P、YouTube 三类入口和附列表参数、通用公网正例；错成员/纯批量拒绝且无媒体；Java 逐跳与工具实际出网不能访问拒绝地址；缺边界明确 SOURCE_FETCH_UNAVAILABLE；预算/并发/大小/日志限额真实生效；对象或发布故障不产生半媒体或错误删除。

测试入口：来源公开 resolve/download、`POST /media/upload-url`、准备发布接缝；用成员夹具和真实平台分开验证，MySQL/MinIO 使用现有本地服务。E1 未通过不能称真实获取验收通过。

## Comments

- 2026-11-22：已领取，开始先测试再实现；不修改 S4 或分析受理。
- 2026-11-22：代码及自动化已落地，真实数据库/对象与部分 HTTP 路径通过；E1 公网 DNS 和双平台真实获取未通过，保留 claimed，不能以实现替代运行验收。见 [执行记录](../../s3-execution.md)。
- 2026-11-22：新镜像的受控重定向、清单片段、重绑定、NAT、权限、进程树及资源失败出口通过；公网 DNS 仍受 Clash Fake-IP 影响，待用户完成切换后继续真实获取，不放宽地址检查。
