# S10 后端与真实依赖验收

2026-11-26，Windows，本次 worktree 的 Java 后端。整体实施与双端证据见[执行记录](s10-execution.md)，范围见[对齐记录](s10-alignment.md)。本记录只说明实际执行的后端检查，不代替浏览器验收。

## 环境与构建

- 后端 `127.0.0.1:9110`，前端 `127.0.0.1:4310`。真实 MySQL 8、Redis、MinIO、RocketMQ、Qdrant；MQ topic/group 和 Qdrant collection 使用本次 S10 的独立名字。会话、数据库和对象存储凭据只从本地配置读取。
- 本地 ASR/LLM/Embedding 计数替身分别使用回环入口。平台导入使用已有受限镜像 `frameread-source:s4-subtitles-20261123`；平台下载及字幕为真实网络输入，模型输出为替身，两类证据分开判断。
- `server/target/server-0.0.1-SNAPSHOT.jar` 的 SHA-256 为 `F6C54917EFDE7791B87B7D0E1298F73AD0176C15B26E85D138D05A961EA04A46`。最终构建后已重启本任务后端，未停止其他应用。
- 后端全量 `mvnw.cmd -o package`：440 项，438 通过，2 项因镜像变量未设置而跳过，0 失败、0 错误。随后使用现有镜像补跑 `BoundedSourceRuntimeTest,SourceSubtitleRuntimeTest`，2 项全部通过。未修改后端业务源码或削弱断言。
- 全量启用 S1/S2/S3/S4/S5/S6/S8 的 MySQL、固定材料流及 ffmpeg 接缝；补测分别验证容器受限网络、完整停止和受控字幕枚举零视频下载。构建日志在本地 `tmp/s10-verification/runtime/backend-full.log`，容器补测在 `source-runtime-tests.log`。

## API、持久状态与配套功能

`tmp/s10-verification/runtime/accept-s10.py`、`continue-api.py`、`companion-api.py` 通过独立 `curl.exe` 请求将响应保存至各自文件，再解析验证。共 30 项行为断言通过。

| 场景 | 实际结果 |
| --- | --- |
| 健康与身份 | `/health` 返回 `UP`；无会话媒体列表 401；其他账号读取目标来源、播放和作用域被拒；普通账号失败管理 403。 |
| 普通分析、复用与跨账号 | 源媒体 `1732` 为 `LOCAL` 且有调用账本；同用户目标 `1733` 为 `REPORT_REUSE`、该受理模型账本为零，正文相同而完成身份独立。相同文件的另一账号媒体 `1734` 为 `LOCAL` 且有模型调用。 |
| 删源与重开 | 删除 `1732` 后其状态 404；`1733` 原作用域仍完成，正文、完成身份不变，来源与证据读取正常。 |
| 同媒体两个作用域 | `1733` 的普通目标和第二目标均完成，供 Web 实际选择及刷新验收；另一次显式修订使用第三目标，原目标报告保留。 |
| 分片续传 | 两片上传在缺片时拒绝完成，回查仅确认 `[0]`；首片相同内容重传后继续第二片，重复完成返回同一媒体。删除后再次完成不能生成新媒体。另一账号不能读取上传会话。 |
| 独立文字、MP3 | 独立文字提取完成且有正文；MP3 实际转码字节非空。TXT/Markdown 的客户端导出见双端执行记录。 |
| 追问、反馈、修订 | 带完成身份追问返回回答且正式正文和身份不变；旧身份返回 409 `REPORT_CHANGED`。普通反馈可读回。显式新目标修订 202 后完成，形成新身份并保留原作用域。 |
| 既有评估接口 | 已完成报告的 `agent-evaluation` 可读取。 |
| 失败管理 | 本次独立测试账号拥有临时管理员身份。注入第三次尝试已失联的任务后，扫描收敛失败，真实 MQ 失败通知为 `SENT`，管理列表可读，管理员重放 202 并完成；重复重放仍 202 且受理代次不变。测试媒体删除并撤回该测试管理员角色。 |
| 最终构建重启 | 重启后 `1733` 的原报告、完成身份、来源与 `REPORT_REUSE` 保持，原受理仍为零模型调用，健康 `UP`。 |

第一次 API 脚本误从错误响应的 `data` 读取稳定 `reason`。实际接口已返回正确 409，修正脚本对信封根字段的解析后从既有目标继续，未重新建样本或修改业务标准。

## 平台与离线评估

首次平台请求返回 `503 SOURCE_FETCH_UNAVAILABLE / RESOLUTION`，本机启动配置没有指定来源镜像。补齐已有镜像并重启后，公开 YouTube `jNQXAC9IVRw`（19 秒）实际下载及分析完成，媒体 `1795`。分析后来源为 `SUBTITLE / FIXED / en / MANUAL`，证明真实平台人工字幕被采用；重开与跨媒体复用结果在整体执行记录登记。

MV3 实际再次导入得到目标 `1796`。`platform-reuse-proof.py 1796` 对实际接口、账本、MinIO 与 Qdrant 进行补核对：

- 两媒体均采用真实英语人工字幕；目标原作用域 `REPORT_REUSE`，该受理模型调用为零，正文与源相同而完成身份独立。
- 目标帧位于自己的 `media/1796/evidence-frames/` 资源命名空间，与源引用不同；通过授权帧接口读到的实际 JPEG SHA-256 相同。
- 目标另一个新分析目标走正常 Agent 分析以触发派生准备。源和目标均发布真实 Qdrant 索引，绑定同指纹/版本、不同媒体及 generation，文档向量逐项相同，Embedding 计数替身中相应文档输入计数没有增加。没有把查询 Embedding 与文档 Embedding 混为一谈。

原平台报告作用域保持可读。详细证据位于本地 `platform-reuse-1796.json`、独立 HTTP 响应与 `embedding-counts.json`。向量存储是真实 Qdrant，Embedding 供应方仍为本地计数替身。

Web 随后通过实际页面导入同 URL，手动启动分析得到 `1798`；对应原作用域也为 `REPORT_REUSE`、零模型调用，采用英语人工字幕。删除平台源 `1795` 后其来源接口 404，`1796` 与 `1798` 原报告的正文和完成身份不变，目标授权帧读取的实际 JPEG 字节不变。浏览器在删源后的实际重开由整体执行记录登记。后端证据位于 `platform-delete-result.json`。

另一个账号导入相同公开视频得到 `1797`，独立 `LOCAL` 分析完成且有 5 条模型调用，不能读取 `1796` 来源。该次平台字幕获取不可用，按合同回退为 `FIXED / ASR / FRAGMENT`，因此不声称此次跨账号采用了与账号 A 相同的字幕材料。相同字节和 ASR 条件下跨账号不复用另由前述 `1734` 场景核对。原平台专项脚本误假定该次也必为字幕，修正验收假设后对既有 `1797` 复核，没有再次导入或提交；精确采用事实见 `platform-foreign.json`。

既有离线评估入口已实际执行全部 4 个 golden task。计数替身输出在 4 例中均为结构有效，但关键词及证据质量不满足阈值，质量通过为 0/4。该结果不能写成真实模型质量通过。

计划向项目已配置的 HTTPS host `api.deepseek.com`、模型 `deepseek-flash` 发送现有 golden task 及 Agent 提示补测真实质量，但自动审批拒绝了 `run-offline-real.ps1` 的宿主执行：具体外部 destination 和 payload 未获明确授权，被判定为潜在敏感数据外发。脚本未运行，没有绕过或发送真实请求。拟发送的 golden task 是已跟踪的 `server/src/main/resources/evaluation/golden-video-tasks.json`：二叉树课程、会议待办、npm 构建录屏和音画日期冲突。真实供应方离线质量仍未验证。

本地 HTTP、SQL 查询、账本和重启证据位于忽略目录 `tmp/s10-verification/runtime/`，其中账号文件不提交。独立 Linux 部署和最终真实模型质量不由本记录宣称通过。
