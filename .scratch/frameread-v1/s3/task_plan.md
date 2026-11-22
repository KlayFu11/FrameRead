# S3 执行计划

日期：2026-11-22。当前分支 `wincodex/s3-source-alignment`，代码基线 `ca51a4b`。用户确认整体设计并以 implement 授权实施、验证与当前分支 commit；无 push 授权。保留用户原 `.gitignore` 修改及 8 个已有 worktree。

完成标准：C-S 固化、纵向 Ticket 落地、与最终代码匹配的自动化/真实接口/两端交互/异常恢复证据、两轴审查和完整自审、状态回写及 commit。真实平台和 E1 缺失必须明确保留，不能把离线通过写为 G-S。

| 阶段 | 路径/结果 | 状态 |
| --- | --- | --- |
| 依据固化 | [C-S 1.0](spec.md)、[ADR 0006](../../../docs/adr/0006-persist-url-import-preparation.md)、[Grill](../s3-alignment.md) | 已完成 |
| 01 单视频保存 | [Ticket 01](issues/01-save-single-source.md) | 实现/自动化通过，E1/真实平台运行验收未通过 |
| 02 核对与恢复 | [Ticket 02](issues/02-reconcile-and-cleanup.md) | 实现/自动化及局部运行通过，完整重启出口待验收 |
| 03 两端续用与合验 | [Ticket 03](issues/03-client-reconciliation.md) | 实现/自动化及真实页面夹具通过，平台端到端/MV3 待验收 |
| 合验与审查 | [执行记录](../s3-execution.md)，完整测试、API、浏览器、双轴审查及两轮自审 | 139/39/70、工具 3 项、打包及浏览器/API 通过；两轴发现已修复，最终两轮完整自审无新增发现 |
| 交付 | 回写交付计划，commit 本次内容，排除用户 `.gitignore` | 本记录随 S3 实现提交；具体 commit 以包含本文件的提交为准，G-S 仍未验收 |

风险：E1 实测公网 DNS 返回保留网段，完整出口未通过；双平台实际获取失败；同步长请求可能响应不明；对象写入取消不能证明结算。失败只阻止依赖出口，未将局部通过写为 G-S。

验证入口：`server/mvnw.cmd test`，`client/npm test`、`npm run build`，`extension/node --test`；工程脚本语法/Compose，真实依赖及客户端按 Ticket 留证。使用现有 JDK21、Maven 本地缓存和应用配置，不输出凭据。

## 会话日志

- 2026-11-22：核实分支、工作区与 worktree；Q1～Q8 和整体设计已确认，冻结 C-S 1.0。主代理负责准备记录/原子发布/来源 API/整合；独立 worker 负责来源与 E1、client/extension，文件范围分离。
- 2026-11-22：实现、红绿和两轴审查后修复完成。后端全套 139 项及 package、Web 39 项及 build、扩展 70 项、工具 3 项通过；本轮 jar 的归属/删除/来源错误 API、两端真实页面夹具及跨窗口锁复测通过。最终成员长度修复后，重新完成两轮无新增发现的完整自审。原始记录和限制已写执行记录，提交排除用户 `.gitignore`，未 push。
