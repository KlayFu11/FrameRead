# S11 已确认业务实现与验收

2026-11-27，分支 `wincodex/docs-s11-web-design-alignment`，基线 `11736a3`。消费 [S11 对齐](s11-alignment.md)、[局部契约](s11/spec.md)和[实施计划](s11/task_plan.md)。当前交付为已确认的 Q2 与生命周期业务改动。后续用户已确认 D1/A3-21 后置，见[交付计划](delivery-plan.md)；D1 缺失不阻塞功能开发、测试和 S12 功能工程验收，A3-21 仍未通过。

## 实现

- `client/src/useMediaIntake.js` 由应用根持有单个接入流程；`MediaIntakePanel.vue` 只呈现状态、发出动作。上传和导入先更新资料库，再检查会话、请求与选择代次；中途改选或 A→B→A 不自动打开，提供明确的已保存媒体入口。
- `useAnalysisWorkspace.js` 暴露选择有效性捕获；关闭、改选、草稿目标/模式往返修改、修订及会话变化使旧导航意图失效。追问捕获 `completionId`，不写入替换后的报告；检索不能跨入同媒体的转写面板。排队保留当前页面已读取的报告，实际处理开始清理旧正文，完成时同步安装正文和完成身份。
- `mediaDownload.js` 捕获媒体、文件名、会话和取消信号。读取响应及 Blob 后再次检查；退出、目标删除及应用卸载后的迟到下载和提示失效。统一清理 Blob URL 和临时节点。
- 本地删除与明确的远端删除事件共用应用层清理；使用本会话已删媒体集合过滤列表，保留其他媒体正在进行的刷新，清理目标的线索、完成入口和工作区。导入响应及本地线索写入期间发生删除时再次清理，避免线索复活。关闭面板移除播放器，旧播放响应及延迟定位不重新绑定资源；应用卸载前显式释放播放器。
- 保留旧报告期间仍展示重连和期限回查提示，等待期间禁用追问、反馈和再次修订，报告阅读与导出继续可用。

未增加后端 API、数据表、状态库或路由库；沿用既有 Vue composable、共享来源错误协议和任务订阅管理。

## 验证

本地证据位于仓库忽略目录 `tmp/s11-verification/`。前端 `http://127.0.0.1:4312`，后端 `http://127.0.0.1:9111`，Java 21，真实 MySQL、Redis、MinIO 与媒体工具；专用 RocketMQ topic/group 和 Qdrant collection。本轮不调用模型。配置入口为既有环境导入脚本及本地 `run-backend.ps1`，日志为 `backend.log`，不记录凭证。

| 检查 | 结果及证据 |
| --- | --- |
| Web 自动化 | `cd client; npm test`：82 项通过，零失败/跳过，见 `web-tests.log`。覆盖选择代次、草稿往返、同作用域修订、报告更替、检索、会话、本地/远端删除及下载资源清理。 |
| Web 构建 | `cd client; npm run build` 通过。 |
| 扩展回归 | `node --test extension/tests/*.test.js`：84 项通过，零失败/跳过，见 `extension-tests.log`。扩展业务未修改。 |
| 实际 Web + 真实后端 | `node tmp/s11-verification/browser.cjs`：真实本地分片上传自动打开；实际点击播放后关闭面板，原视频节点脱离 DOM、暂停且移除 src；第二次上传在服务端保存后延迟响应，改选仍留在旧工作区、显式打开成功；真实 ffmpeg MP3 下载文件名及内容有效；响应延迟期间退出不触发下载或成功提示。6 项通过，页面异常为零，见 `browser-evidence.json`。 |
| 受控来源响应 | 上述脚本的 URL 保存响应使用已有媒体 fixture，验证 A→B→A 不重开，只有一次导入请求。不是新一次真实平台下载验收。 |
| 实际 Web + 受控 HTTP/SSE | `node tmp/s11-verification/workspace-browser.cjs`：实际点击追问和修订，排队保留旧报告、处理时清空、完成显示新报告、迟到旧追问丢弃；一次显式修订，分析及 AUTO 路由提交为零；关闭面板没有播放器；A 入库列表等待时删除 B，最终有 A、无 B。见 `workspace-evidence.json`。不代表真实模型/修订 worker 运行。 |
| 远端删除与迟到下载 | `node tmp/s11-verification/remote-delete.cjs`：实际打开工作区建立流、关闭面板后下载，收到 `media_deleted` 事件后列表与旧工作区清空，随后放行音频响应，下载次数为零、无成功提示和页面异常。见 `remote-delete-evidence.json`；使用受控 HTTP/SSE。 |
| 展示卸载/重挂载 | `node tmp/s11-verification/remount.cjs`：真实 Vue 组件被移除并新建，根协调只请求一次，未取消，重挂载呈现同一忙碌状态，保存后刷新并打开一次。见 `remount-evidence.json`。使用受控上传依赖。 |
| 探针与权限 | 独立 curl 响应 `health.json` 为 `UP`；`unauthorized-list.json` 为 `40100`。登录后资源操作由真实浏览器携带会话验证。 |
| 页面证据 | `upload-keeps-selection.png`、`import-completed.png`、`logout-download.png`、`revision-queued.png`、`revision-completed.png`、`delete-during-intake.png`；另保留空态与 390×844 窄屏截图，窄屏无水平溢出。只作业务呈现检查，不充当 D1。 |

验收脚本曾因受限 Chromium 启动及错误按钮/状态定位器失败，已通过平台批准机制启动浏览器并修正定位器。播放器检查追加实际播放前置，修正原生控制条点击坐标，使用明确的关闭按钮并等待节点卸载；避免“播放器原本不存在”造成空通过。最终运行结果以上述 JSON 为准，未削弱业务断言。

最终连续两轮审查覆盖已跟踪差异、新增源码与测试，以及验收断言和证据。第一轮核查导航、会话、删除、报告身份及资源生命周期，第二轮反查异步时序与测试是否能捕获缺陷，均未发现新的业务阻断问题。`git diff --check` 通过。已确认业务范围完成；设计输入缺失的整体签收继续按下述边界保留。

## 边界

- 当前状态 API 在 `QUEUED` 不返回旧正文，因此本轮证明的是页面已读取报告在排队期间继续可读；排队期间刷新恢复旧正文没有本轮运行证据。未擅自增加后端读取契约。
- 原作用域恢复、状态版本、取消续传、账号切换、删除及正文导出等复用本轮自动化；未声称全部 A3 或新一次完整双平台真实字幕/ASR 旅程通过。S10 的既存缺口仍见 [S10 收尾矩阵](s10-closeout.md)。
- D1 的路径、版本、页面/组件和视口清单仍缺失，A3-21 按后续确认独立后置。2026-11-29 已按授权提交 S11 `a30af3f`，并以 `c68a4b2` 合入 S12 最终功能工程验收，见[S12结果](s12-execution.md#集成结果)。未push，原 `.vscode/` 及八个历史 worktree 保留。
