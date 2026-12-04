# Windows 本地运行

此入口用于宿主机运行 Java/Vue/媒体工具、Docker Compose 运行中间件的本地实例。当前 S0 的样本、实测结果和缺口见 [S0 执行记录](../../.scratch/frameread-v1/s0-execution.md)。URL 下载隔离仍按 [SPEC](../prototype/SPEC.md#spec-verification) 单独验证。

## 准备

使用 PowerShell 7.5 或更新版本、JDK 21、Node.js 22 或更新版本，以及 Docker Desktop 的 Linux containers。宿主机需有 FFmpeg/ffprobe、Tesseract 和 `eng`、`chi_sim` 语言数据。`java -version`、`node --version`、`ffprobe -version`、`tesseract --list-langs` 应能执行；也可通过下面的路径参数只为当前进程补齐工具。

将根目录 `.env.example` 复制为 `.env`，更换所有 `change-*` 占位凭证。新数据库保持 `DB_USERNAME` 与 `MYSQL_APP_USER` 相同。应用默认绑定 `127.0.0.1:9090`；Compose 需要本地端口 `3307`、`6379`、`9000`、`9001`、`6333`、`9876`、`10909`、`10911` 可用。已有实例的数据目录或端口不能直接复用为另一套独立实例。

模型配置支持以下两种现有入口：

- 沿用 SiliconFlow：配置 `SILICONFLOW_API_KEY`，保留样例中的 URL 和模型设置。
- 使用独立供应商：配置 `LLM_API_KEY`、`LLM_BASE_URL`、`LLM_MODEL`；分别配置 `ASR_API_KEY`、`ASR_URL`、`ASR_MODEL` 和需要的 Embedding 服务。独立键优先，只有未定义时才回退到旧的共享配置。显式空凭证会禁用对应适配器。

本次 DeepSeek ASR 使用 `https://api.deepseek.com/v1/tools/asr`，`ASR_MODEL=` 保持空值，音频为单声道 16 kHz PCM WAV。空环境变量需由上述 PowerShell 版本保留。只填写 LLM key 不能证明 ASR 可用。没有 Embedding key 时，当前实现可能使用关键词降级；这不代表向量路径验收通过。模型名和服务权限以账号及供应商实际返回为准。

`.env` 只保存于本地，不提交。价格配置为 `0` 表示未配置成本估算，不能据此认定实际调用免费。

本次完整视频首次运行触发默认 `AGENT_MAX_DURATION_MS=120000` 的预算终止，后续本地验证使用 `600000`，保留失败证据。需要调整时在 `.env` 明确设置并重启后端；不能把预算失败解释成模型服务不可用，也不能跳过终态检查。

## 启动

在仓库根目录执行。工具已在 PATH 时可省略相应路径参数；以下路径需替换为本机实际目录。

```powershell
./scripts/dev-up.ps1 -JavaHome 'C:/tools/jdk-21' -NodeDirectory 'C:/tools/node' -FfmpegDirectory 'C:/tools/ffmpeg/bin' -OcrCommand 'C:/tools/tesseract/tesseract.exe' -StartBackend
```

脚本按数据解析 `.env`，仅修改当前进程环境，检查工具与开发配置，等待中间件健康并初始化 MQ topic，随后以前台方式启动后端。省略 `-StartBackend` 只启动和检查中间件。独立终端需要重新加载 `.env`，环境变量不会自动跨终端继承。

若原固定 MinIO Quay 镜像无法拉取，先执行同版本官方二进制的本地构建：

```powershell
./scripts/build-minio.ps1
```

成功后在本地 `.env` 明确设置 `MINIO_IMAGE=frameread/minio:RELEASE.2025-09-07T16-13-09Z`，再运行启动命令。脚本核对固定摘要并输出真实版本；没有配置覆盖时，Compose 仍使用原 Quay 镜像。下载中断可重跑，摘要不匹配时不会构建。

另开 PowerShell 终端，在仓库根目录加载同一配置和 Node 路径，再启动 Web：

```powershell
./scripts/import-env.ps1
$env:PATH = 'C:/tools/node;' + $env:PATH
Set-Location client
npm ci
npm run dev -- --host 127.0.0.1 --port 5173 --strictPort
```

打开 `http://127.0.0.1:5173/`，注册后登录，选择本地视频，等分片完成，再选择模式与目标并手动分析。HTTP `202` 只表示受理，需继续等到报告完成。完成后检查时码跳转、关闭面板再打开和刷新回读。

## 检查与停止

后端使用同一配置和 JDK 在 `server/` 执行 `./mvnw.cmd test`。Web 在 `client/` 执行 `npm test`、`npm run build`；扩展在 `extension/` 执行 `node --test tests/*.test.js`。环境加载器的回归入口为根目录 `./scripts/tests/import-env.test.ps1`。

在各自启动终端用 `Ctrl+C` 停止应用。需要停止本实例中间件时，在加载相同 `.env` 的根目录终端执行 `docker compose stop`。不要使用 `down -v` 或删除数据目录来代替普通停止。此说明没有验证 Bash 入口、平台 URL 下载隔离或完整 V1 验收。
