# 01：保存经成员核对的单视频

Type: task
Status: resolved
Implementation: implemented
Automation: passed
Runtime: passed on Windows Docker Linux; all required real source entry forms and selected members verified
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
- 2026-11-22 首轮续验：受控重定向、清单片段、重绑定、NAT、权限、进程树及资源失败出口通过。首次 redir-host 切换后公网 probe、通用 MP4 和 YouTube watch/youtu.be 通过；当时 Bili 下载返回 HTTP 567，其余入口未齐，保留 claimed。后续修复与完整验收见 Answer，地址拒绝未放宽。

## Answer

最终镜像和代码已补齐实际入口：用户 Shorts、watch/youtu.be、原始 `/zh-Hans/video/` P2/P3，公开 view 确认的 av 缺省 P1，自行发现的真实 b23 及附 list 单视频，另以通用 MP4 回归。规范成员、单 P 完整时长、真实对象字节及数据库 SHA-256 一致。局部修复本地化路径、7 字段元数据投影和原生 Range 均有红绿回归，未放宽成员、安全或限额。最终工具 8 项、5 组 E1 边界及 Java→Docker focused 通过，G-S 本机验收通过。失败样本和物理全量/独立 Linux 限制保留在[执行记录](../../s3-execution.md)。
