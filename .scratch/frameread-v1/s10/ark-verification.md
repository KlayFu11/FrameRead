# Ark 真实长视频检索补证

2026-11-27，基于 `ebeecf2` 后的 Ark 适配代码，在 Windows 独立后端 9114、Web 4310、真实 MySQL/Redis/MinIO/RocketMQ/Qdrant 下运行。客户端源码不变。凭据仅从主仓库被忽略的 `.env` 装载，不进入本记录或提交。

## 配置与实现

`EMBEDDING_PROTOCOL=ark-multimodal`，`EMBEDDING_BASE_URL=https://ark.cn-beijing.volces.com/api/v3`，`EMBEDDING_MODEL=doubao-embedding-vision-251215`，专用 `EMBEDDING_API_KEY`。客户端追加 `/embeddings/multimodal`，发送单个 typed text item 和 `encoding_format=float`，读取 `data.embedding`。这是多模态接口的文本输入，不宣称上传了视频或图像给 Embedding 模型。

默认 `openai` 保留原请求/响应格式、旧构造入口、SiliconFlow 回退及索引兼容键；Ark 索引身份追加协议。Ark 缺少专用密钥或地址时启动失败，不会将其他供应方凭据发往 Ark，也不会将 Ark 请求回退到旧地址。显式空专用 OpenAI 密钥仍禁用调用。预算、超时及有限数值向量检查沿用既有契约。

## 实际结果

- 视频为 YouTube `aircAruvnKk` 的实际下载文件，104216452 字节，播放器时长 1119.991293 秒。媒体 `2090` 以本地上传方式进入，不复用其他媒体报告或材料；来源为 `LOCAL`、固定文本为 `NONE`。真实 FFmpeg 帧和 Tesseract OCR 形成 4 块，DeepSeek 生成摘要，Ark 生成每块 2048 维向量并发布 Qdrant。
- `activation` 和同义问题 `How do successive layers turn pixel brightness into recognition of a numeral?` 返回 `HYBRID`，重启后分别 6/8 个 OCR 命中。首次关键词为 1 个，模型规划/匹配具有波动；不要求两次结果完全相同。无关面包问题返回 0 个并带 `NO_MATCH`。命中均为本媒体帧、`FRAME_PTS`；同义问题还调用既有规划/匹配模型，不能将结果全归因于向量模型。
- 首轮报告触发现有 50000 Token 预算，以 `ANALYSIS_BUDGET_EXHAUSTED` 失败。保留原结果后，仅将任务实例验收预算显式改为 120000，重启并重试同一作用域。正式报告完成，Critic 通过；本次 trace 只有查询 Embedding 1 次，没有重新分块、OCR、文档 Embedding 或摘要。没有修改默认预算、测试判据或模型产物。
- 真实追问沿正式 `completionId` 返回 1760 字符，区分视频 OCR、推断和片外数学背景；指出 ReLU 并非限制在 0～1，未将 OCR 未读出的端点作为视频事实。OCR 方程仍有噪声，不作逐词时码或完美识别声明。
- 实际 Web 登录、打开 Video Agent、从分析记录选择既有作用域、搜索、点击首条证据，将真实播放器定位至 `630.016196s`，目标 `630s`；再输入无关问题显示空结果。控制台无页面异常，网络零分析/路由/导入 POST。已查看[命中截图](verification/ark-browser-hybrid.png)和[空结果截图](verification/ark-browser-empty.png)。
- 已发布快照 SHA-256 在首次失败、重启、报告重试、检索及追问后均为 `f5b09ab0d665bf31fa577f02a1c3e1d0f44bd12aa1713dc0da93cbcb0ea2dd0c`；四字段绑定不变。另一账号检索该媒体得到 HTTP403。

报告、追问、各查询实际响应、浏览器网络和初次失败 trace 见[脱敏证据](verification/ark-real-retrieval.json)。原始 curl、数据库快照、配置测试和日志保存在忽略目录 `tmp/s10-closeout/`。验收后停止任务后端，避免共享测试库的定时扫描干扰最终全量检查。

## 未通过与排除项

先前媒体 `2089` 平台字幕失败后使用了 ASR 替身；它只作为诊断，不纳入真实内容质量验收。`2090` 明确禁用 ASR 凭据，19 个片段均在 HTTP 前因缺少密钥失败，`asrCalls` 是尝试计数，不能写成 ASR 为零。G-R 的真实模型和长视频子项已补证；整套 S5 矩阵仍区分本次运行和既有证据，没有新增真实 ASR 门禁。完整 S10 仍受 P10-01 的双平台 fresh 字幕和真实 Bilibili 分 P 证据约束。

新增匿名 Bilibili 探针覆盖 `BV1J94y177Nt` P8、`BV1rL4y177Xg` P1、`BV1y34y1t7Sx` P8、`BV1CVQnBREu7` P1，均为 player HTTP200/code0、`need_login_subtitle=true`、字幕列表空，见[脱敏探针结果](verification/bili-anonymous-subtitles.json)。没有使用用户 Cookie，没有实际分 P 播放器正例；结论仅针对这些样本。P10-01 与真实 Bilibili 同/错 P 证据继续未通过，不降低门槛。
