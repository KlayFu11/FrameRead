# 本地 Bilibili 字幕登录态

默认不配置登录态，来源请求保持匿名。需要使用本人登录态获取公开视频的字幕元数据时，可通过 `BILIBILI_COOKIE_FILE` 指定本地 UTF-8 文本文件。该配置不提供私有视频导入，不影响 FrameRead 用户/媒体权限，也不改变已经固定的材料和报告。

## 取得并保存

1. 在自己的浏览器登录 Bilibili，打开任意普通视频页，按 F12 打开开发者工具。
2. 进入“应用程序 / Application”，展开 Cookie，选择 `https://www.bilibili.com`，找到 `SESSDATA`，复制其 Value。不要把这个值发送到聊天、日志或 Issue。
3. 在 Git 忽略的私有目录新建文件，例如 `secrets/bilibili-cookie.txt`，内容为一行 `SESSDATA=实际复制的值`。保留值原样，不加 `Cookie:` 前缀，不解码、不插入换行；使用 UTF-8 保存。

文件最多 16 KiB，允许一个结尾换行。需提供其他 Cookie 时使用标准 `name=value; name=value` 格式。Linux 文件设为本人可读，例如目录 700、文件 600；文件不提交到 Git，也不放进构建上下文或下载容器。

## 配置与验证

在应用实际运行环境的私有 `.env` 中设置 `BILIBILI_COOKIE_FILE=/absolute/private/path/bilibili-cookie.txt`，再按原启动入口重启应用。Windows 保存的文件需先复制到专用 Linux 实例的私有目录，配置填写 Linux 可读取的路径。S12 当前使用的 Windows 填写文件为主仓库 `secrets/s12/bilibili-cookie.txt`，复制目标为专用 checkout 的 `secrets/bilibili-cookie.txt`；该复制和本地 `.env` 配置由本次验收执行者完成。

文件路径不变时，更换文件内容会在后续字幕元数据请求读取；取消配置后重启恢复匿名。缺文件、符号链接、格式错误或不可读返回不含路径/凭据的 `BILIBILI_CREDENTIALS_INVALID`。失效登录态可能仍返回空字幕列表或平台失败，配置存在不表示登录成功；无可用字幕时仍按原材料契约回退 ASR。

凭据只发给已经重新核对 BVID/P/cid 的 HTTPS player 元数据初始请求。通用链接、view 核对、字幕 CDN 原件、重定向和受限下载容器均不接收 Cookie，网络与期限限制保持原有规则。具体边界见[来源 C-S 1.2](../../.scratch/frameread-v1/s3/spec.md#2026-11-27-字幕登录态增量-c-s-12)。

真实验收使用未采用旧材料、未复用报告的新媒体，并核对字幕实际进入报告与追问、同目的 ASR 零调用及帧/OCR；不会仅凭配置文件存在或 HTTP 成功签收。
