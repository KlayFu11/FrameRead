# 独立实例运行与验收

范围与判据见 [S12 协议](../../.scratch/frameread-v1/s12/spec.md)和[对齐记录](../../.scratch/frameread-v1/s12-alignment.md)。以下是可从新 checkout 执行的工程入口，不代替原模块业务判断，也不表示验收已通过。

## 准备与启动

在专用 `FrameRead-S12` WSL2 发行版自己的 Linux 文件系统 checkout 最终 S12 分支，安装 Java 21+、Node 22+、Docker Engine/Compose、FFmpeg/ffprobe、Tesseract `eng`/`chi_sim`、Python 3、curl、iproute2。记录发行版镜像摘要和版本；不要使用 `/mnt/` checkout、旧数据、Docker Desktop socket 或外部 context。

[WSL 官方说明](https://learn.microsoft.com/en-us/windows/wsl/systemd/)指出 systemd 服务不会保持发行版存活。Windows 侧先执行 `./scripts/s12-wsl.ps1 hold`，再运行 Linux 启动入口；`status` 核对持有进程，`release` 仅停止所记录的 Windows 会话。入口固定 `FrameRead-S12`，以 PID、开始时间、可执行文件和命令行校验归属，记录保存在共用仓库根目录 `runtime/`，不会因移除某个 worktree 丢失。释放前先结束本次验收并停止对应应用/设施，否则发行版空闲退出可能中断它们。不注册开机任务、不更改全局 WSL 配置；专用发行版终止重启验收后需重新 `hold` 并按原入口启动。

复制 [s12.env.example](s12.env.example) 为 checkout 根目录 `.env`，配置新实例密码和已有供应商模型凭据。按[来源 runtime](../source-runtime/README.md)在此发行版 Engine 中构建 `frameread-source:s12`，登记网关/宿主及部署保留网络后复跑来源边界。MinIO endpoint 必须同时供 Linux 应用和 Windows 浏览器访问，不改签名后的 URL。

也可用 `python3 scripts/acceptance/prepare_env.py PROVIDER_ENV .env --denied-networks CIDRS` 生成全新私有配置。入口只复制模型供应商键，设施密码重新生成，不执行源文件、不覆盖既存目标，也不输出凭证。`CIDRS` 应填写实际网关/宿主及部署保留网段，不能照抄别的实例。现有 `YTDLP_COOKIES` 仅供旧工具使用，受限来源和 Bilibili 字幕入口没有消费它；不能将配置该变量视为登录态字幕已经可用。

用户选择启用 Bilibili 字幕登录态时，按[本地配置说明](../../docs/deployment/bilibili-subtitles.md)设置 `BILIBILI_COOKIE_FILE`。新实例需独立准备私有文件，配置生成器不自动复用旧实例的凭据文件路径。它只影响字幕 player 元数据，不传给来源下载器；fresh 采用仍须实测。

若固定 MinIO Quay 仓库返回鉴权错误，在本实例安装 Docker Buildx 后运行 `bash scripts/build-minio.sh`，再在私有 `.env` 设置 `MINIO_IMAGE=frameread/minio:RELEASE.2025-09-07T16-13-09Z`。该入口与原 [Windows 入口](../build-minio.ps1)使用同一官方版本、二进制摘要及 Dockerfile，不复用旧实例业务数据。构建固定 `DOCKER_HOST=unix:///var/run/docker.sock`，不要继承外部 context。

```bash
bash scripts/s12-instance.sh preflight
bash scripts/s12-instance.sh build
bash scripts/s12-instance.sh up
bash scripts/s12-instance.sh identity
bash scripts/s12-instance.sh status
```

入口固定本地 Docker socket、专用 Docker 配置目录和 Compose project。API/Web 为 `127.0.0.1:19190`/`127.0.0.1:15173`；其他端口直接查样例。服务只监听回环地址。必须另外检查 Windows→WSL localhost 的实际可达性，不自动切换监听或网络模式。

日志及进程身份位于 `runtime/s12/`，启动时记录 PID/启动时钟/cwd，停止时核对同一身份。`stop` 只停止本入口持有的 Web/Java，保留中间件和数据；`restart` 停止后按原配置启动。中间件重启使用本实例的 Compose，发行版重启仅终止 `FrameRead-S12`。三种动作分别取证，不能执行全局 WSL 关闭。

```bash
bash scripts/s12-instance.sh stop
bash scripts/s12-instance.sh restart
```

`identity` 记录代码/差异、有效资源、Engine、Compose、迁移、锁文件与工具版本。其后须以专用账号和样本，从真实 API、目标 DB、应用日志及浏览器 API/SSE/对象请求关联目标身份；健康探针本身不证明业务通过。

## 扩展与浏览器

在已经存在的父目录中生成全新扩展目录：

```bash
node scripts/package-extension.mjs runtime/s12-extension http://127.0.0.1:19190
```

产物中的 API base 与 host permission 一起更新。使用独立浏览器 profile 加载产物，将实际扩展 ID 的精确 origin 加入本地 `CORS_ALLOWED_ORIGINS` 并重启后端。分别记录实际 Web 点击与 MV3 侧栏/原页操作、网络和截图。源码的开发默认地址保持不变；既存输出目录被拒绝，不覆盖正在使用的产物。

## 自动化与离线评估

专用实例就绪后，使用真实视频运行 API 验收；输出目录必须全新。随后在可访问这些回环入口的浏览器环境中运行 Web 验收，依赖在本目录独立安装：

```bash
python3 scripts/acceptance/api.py /absolute/path/sample.mp4 runtime/s12/api-RUN_ID
npm ci --prefix scripts/acceptance
node scripts/acceptance/web.mjs runtime/s12/api-RUN_ID/private-browser-session.json runtime/s12/web-RUN_ID
```

API 入口核对目标数据库、模型调用、同用户复用、跨用户隔离、删除来源后回读和对象地址；Web 入口执行登录、打开、导出、反馈、追问、播放与刷新回读。`private-browser-session.json` 含本运行账号，只留私有运行目录；跨环境使用时复制到私有临时位置，不提交或展示内容。浏览器可通过 `PLAYWRIGHT_CHROMIUM_EXECUTABLE` 指定已有兼容 Chromium。两个入口只覆盖实际通过的断言，不覆盖全部 A3；截图还需实际查看。

与真实旅程同时运行 `python3 scripts/acceptance/resources.py runtime/s12/resources-RUN_ID --seconds 1200`，记录本入口拥有的进程组内存活进程的 RSS/各自累计 CPU、WSL 内存及专用 Engine 的容器采样。默认间隔 5 秒，已退出或采样间短命子进程可能遗漏，不能据此宣称完整进程组总 CPU；不把采样最大值称为绝对峰值。API 入口另记录提交至终态耗时与阶段首次观察时间，轮询观察不能替代服务端阶段计时。

```bash
node --test scripts/tests/*.test.mjs
python3 -m unittest discover -s scripts/tests -p 'test_*.py'
cd server && ./mvnw test
cd ../client && npm ci && npm test && npm run build
cd ../extension && node --test
```

Windows 工程测试以 `TEST_BASH` 指定已安装的 Git Bash。设施集成和两个来源镜像测试开关按[对齐记录](../../.scratch/frameread-v1/s12-alignment.md)登记，实际指向专用实例；默认跳过不能计为通过。保存 Surefire XML/Node 原始结果并核对执行、失败和跳过数。

在全新设施上先执行应用启动，使生产 `MinioConfig` 创建私有桶。若应用仍在等待来源镜像，而先运行设施测试，可在完成 Java 打包后仅调用同一生产初始化方法。先加载专用 `.env`，在 `runtime/s12/` 下用 `jar xf /absolute/checkout/server/target/server-0.0.1-SNAPSHOT.jar BOOT-INF/lib` 提取本次 SDK 依赖，再从 checkout 根目录执行 `java -cp 'server/target/classes:runtime/s12/BOOT-INF/lib/*' scripts/acceptance/InitializeObjects.java`。入口只接受专用发行版及 MinIO 地址；它仅初始化桶，不代表应用或业务就绪。

离线评估使用已有 `AGENT_EVALUATION_ENABLED` 与 `agent.evaluation.output-directory` 写入新目录。Java 启动完成后仍必须执行：

```bash
node scripts/acceptance/evaluation.mjs runtime/s12-evaluation/RUN_ID
```

入口逐例核对 golden task 名称/数量、异常、结构、原 `0.8` 评分门槛及 success；缺例、额外/重复任务、异常和低分返回非零。Critic 未通过独立报告为警告，不擅自改变原评分门槛。正常应用启动不得开启评估。

## 功能签收

每个运行记录最终版本及未提交差异、A3、原主责模块、样本摘要、真实/受控类别、配置条件、操作/命令、预期/实际、原始证据、限制和复验触发条件。首次平台字幕排除材料与报告复用，并交叉核对采用原文、来源指纹、报告/追问输入、同目的 ASR 零调用与帧/OCR。

故障在专用实例串行执行，逐例恢复连接/进程后再继续；只清理有本运行归属依据的数据。兼容迁移、物理体积/并发边界和峰值资源按原契约取证，不以稀疏文件或缩小负载替代。最终 A3-01～20、A3-22 缺项仍为未通过；A3-21 明列 D1 后置，不能从汇总消失。
