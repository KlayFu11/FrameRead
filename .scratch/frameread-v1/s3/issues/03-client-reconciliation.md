# 03：两端展示来源、阶段错误与待核对结果

Type: task
Status: claimed
Implementation: implemented
Automation: passed
Runtime: partial; real pages with API fixtures passed, real platform and MV3 install pending
Slice: S3
Blocked by: none
Contract: C-S 1.0 §1、5～6；合验需 01/02 的实际 API，开发可用明确标记的 API 夹具。
Trace: R3-01、R3-03、R3-10～R3-14；A3-06、A3-18～A3-20。

行为：Web 保存后手动分析；扩展确认保存后另行提交分析。两端保留有界隔离线索，丢响应先只读媒体列表，按需看单候选来源，由用户确认，不自动重新导入或猜唯一成功。

可失败验收：正常成功、稳定阶段错误、网络断线、多/无候选、确认前刷新、删除/403/换账号停止、扩展导入成功分析失败分别呈现；24h/10条/账号隔离与退出清理；无可信账号仅会话内；签名 URL/token 不持久；全部核对路径导入请求数不增加。

测试入口：Web `npm test`、`npm run build`；扩展 `node --test`。真实页面交互、截图、控制台/网络与 API 证据另行保留，不能仅单测称交互通过。

## Comments

- 2026-11-22：已领取，客户端文件由独立 worker 拥有；不改分析受理业务。
- 2026-11-22：Web 39 项及 build、扩展 70 项通过；真实页面夹具交互、截图和跨窗口锁通过。扩展使用 Chrome API shim，双平台与真实 MV3 安装未验收，保留 claimed。见 [执行记录](../../s3-execution.md)。
