# Source 受限运行入口

契约见 [C-S](../../.scratch/frameread-v1/s3/spec.md)。Java 来源获取通过本目录镜像运行工具；镜像未配置、Docker 不可用或 namespace/nftables 配置失败时，返回 `SOURCE_FETCH_UNAVAILABLE`，不回退到宿主工具。

在仓库根目录构建并验证：

```powershell
docker build -f scripts/source-runtime/Dockerfile -t frameread-source:2026.10.26 .
./scripts/source-runtime/verify.ps1
.venv/Scripts/python.exe scripts/source-runtime/verify-boundary.py --image frameread-source:2026.10.26
```

通过项目环境变量 `SOURCE_RUNTIME_IMAGE` 指定构建后的镜像名，对应 Spring 配置项 `frameread.source.runtime-image`。`frameread.source.docker-executable` 默认为 `docker`。`SOURCE_DENIED_NETWORKS` 需包含部署环境额外保留的公网入口 CIDR；私网、回环、链路本地、保留地址、容器直连路由和网关自动拒绝。`dns-servers` 默认为 `1.1.1.1`、`1.0.0.1`，只允许公网上的 IPv4 DNS。

运行入口需要 Linux Docker Engine 的 network namespace、veth、nftables 与 namespace mount 能力。Windows 使用 Linux containers；受限入口运行在 Docker 的 Linux 内核中。全容器化部署（`docker-compose.app.yml`）中后端容器需挂载宿主机 `/var/run/docker.sock` 按次拉起 `frameread-source`，这等价于向后端容器授予宿主机 Docker 守护进程控制权，仅适用于受信任的个人自托管或单机环境，切勿在多租户或不受信任宿主机上直接暴露。外链下载容器本身仅绑定当前任务目录，不绑定应用配置、宿主 Docker socket 或用户目录，根文件系统只读，实际工具以 UID 65534、清空附加组、`no-new-privs` 运行。容器内的可信初始化进程在建立 `netns/nftables` 并降权运行工具前，需要完整 8 项 Linux capabilities（`NET_ADMIN`、`SYS_ADMIN`、`SETUID`、`SETGID`、`CHOWN`、`DAC_OVERRIDE`、`KILL`、`SYS_PTRACE`）与 `--security-opt seccomp=unconfined`（分别用于建 namespace、挂载 DNS、调整任务目录属主与降权、终止降权进程及枚举脱离原进程组的 namespace 成员）；降权后的工具不能取得这些能力。在 rootless Docker 或禁止上述能力/seccomp 策略的受限 Docker 环境中，外链下载会按契约返回 `503 SOURCE_FETCH_UNAVAILABLE`，不会回退到宿主机工具。

每次 inspect/download 都创建独立容器和 namespace，父、子 namespace 同时约束出口。工具只允许经批准 DNS 查询和公网 TCP；IPv6 完全拒绝。重定向、清单引用、片段下载及 FFmpeg 子进程继承该边界。Java 自身的平台接口和短链 HTTP 客户端另外逐跳固定已批准 DNS 地址，保留 TLS 原主机校验，禁止代理和自动跳转。

S4 的 `inspect-subtitles` 只枚举已确认 YouTube 成员的字幕描述，不下载视频或字幕原件，仍使用上述容器边界和 1 MiB 元数据上限。Bilibili 通过同一受限 Java HTTP 客户端重新核对 `bvid`、分 P 和 `cid` 后枚举候选。上下文决定顺序及采用后，`SourceSubtitleService.fetch` 按单轨请求获取原件，30 秒且受剩余预算约束，响应最多 16 MiB，可通过 `frameread.source.subtitle-max-bytes` 调低。字幕私有获取地址仅在本次候选中使用，不序列化为公共来源说明或日志。调用方提供独占工作目录，并在 `executionSettled` 确认后回收临时文件。

`SourceSubtitleRuntimeTest` 使用[提取器夹具](fixtures/subtitle_worker.py)，实际执行生产 worker 和容器边界，断言枚举不下载媒体或原件。先按上文构建当前生产镜像，再构建夹具镜像并启用测试：

```powershell
docker build -f scripts/source-runtime/fixtures/subtitle.Dockerfile -t frameread-source:subtitle-fixture .
$env:SOURCE_SUBTITLE_FIXTURE_IMAGE = 'frameread-source:subtitle-fixture'
cd server
./mvnw.cmd '-Dtest=SourceSubtitleRuntimeTest' test
```

生产镜像使用其他标签时，构建夹具增加 `--build-arg SOURCE_RUNTIME_IMAGE=<当前生产镜像>`。夹具不证明真实平台兼容，不用于应用运行配置。S4 的真实依赖开关和结果见[执行记录](../../.scratch/frameread-v1/s4-execution.md)。

默认解析 60 秒，来源阶段共 30 分钟，单次 HTTP 30 秒。Java 仅对明确瞬态最多 3 次尝试；工具的通用 HTTP/分片/extractor 重试器设为单次，避免重试未知限制。`http_budget.py` 覆盖连接及响应体的绝对期限，持续慢速响应超时即结束本次工具，父入口回收整个进程树。原生下载器处理 HTTP/HLS/DASH；镜像的 FFmpeg 包装入口只允许本地 file/pipe，用于合并和处理。FFprobe 核验真实容器及视频流，文件后缀本身不能证明格式。

单个视频上限 2 GiB，任务目录与工具工作区合计 6 GiB，元数据和日志分别 1 MiB。容器内工作区 tmpfs、文件大小 rlimit、日志限额、任务总量和期限共同约束下载。`/task` 是 Java 所有的 bind mount，supervisor 只在 worker 运行期间临时给予穿越权限，保持任务根不可写；worker 的下载和中间文件只允许放在私有 `/task/work`，不能直接创建任务根文件。worker 停止已确认后，supervisor 不跟随 symlink，将 scratch 及其后代恢复为任务根的 uid/gid 和私有可清理权限，再恢复任务根原权限。外层还限制内存、CPU 和 PID 数量。Java 先确认整个容器已停止才消费结果；create/start 回执丢失也按精确容器名回收，停止状态未知时保留容器引用供恢复检查。

`verify.ps1` 创建一次性任务目录并运行实际网络 probe，检查公网连通、IPv4 私网/回环/元数据阻断、IPv6 阻断及子进程继承，随后确认容器停止。结果写到任务专属临时目录，不含来源 URL 或凭证。它只证明该探针覆盖的 E1 行为，不代替双平台实际下载、资源预算、进程树与 S3 完整验收。

`verify-boundary.py` 使用镜像中的生产 runtime，分别运行受控网络/进程树夹具和超时、日志、空间、元数据超限夹具。只读挂载测试入口或故障 worker，不覆盖生产 supervisor。网络夹具先临时移除测试容器中的过滤表，确认各拒绝目标的监听服务确实可达，再恢复生产规则验证阻断，避免把无服务或无路由误算为隔离成功。它固定镜像 ID、创建独立容器并保存退出状态，按唯一名称清理容器；删除失败时须成功查询确认不存在，否则报错并保留名称。默认在系统临时目录留证，`--output` 可指定新的证据目录。2 GiB 文件边界及 6 GiB 任务计量使用稀疏文件，任务监控另用缩小预算触发；不代表 6 GiB 物理下载。测试域名和服务均为明确夹具，不代表平台兼容性通过。

工具固定为 `yt-dlp==2026.10.26`；其 Bilibili extractor 的成员 id 为 `BVID_pN`，Java 同时通过 view API 独立确认对应 cid。FFmpeg、Node.js 和基础镜像由本次实际构建版本确定，验收记录应保存镜像 ID 与版本输出。未挂载用户 cookies，未知平台工具错误统一作为解析/下载失败，不能据文案猜测平台权限限制。

本目录为自主实现的工程适配，不复制第三方 extractor 源码。镜像安装 yt-dlp（Unlicense）、FFmpeg 和系统软件包，分发镜像时应保留各自软件包的许可证与 notices。

工具单元回归可在镜像内运行 `python -B -m unittest discover -s /tests -p 'test_*.py'`，使用只读测试挂载、`--network none` 和临时 `/tmp` tmpfs；测试自身回环 HTTP 仅验证慢速响应和计时器，不代表生产出网边界。`test_source_boundary.py` 是由 `verify-boundary.py` 显式调用的容器入口，不计入 unittest 数量。实际通过/未通过项见 [运行证据](VALIDATION.md) 与 [S3 执行记录](../../.scratch/frameread-v1/s3-execution.md)。
