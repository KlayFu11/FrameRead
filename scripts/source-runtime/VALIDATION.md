# Source 运行证据，2026-11-22

结论：最终镜像的工具回归、Java→Docker、5 组受控边界和真实公网获取通过。通用 MP4、YouTube watch/Shorts/youtu.be/附 list 单视频、Bilibili BV/av/b23 与缺省/指定 P 已实际保存并核对对象及来源；两端真实交互、8 媒体重启与删除回收通过，G-S 已通过本机验收。

环境：Windows、Docker Desktop Linux Engine `29.9.2`，镜像内 Python `3.12.16`、`yt-dlp 2026.10.26`。镜像由本目录 Dockerfile 构建，运行时未挂载用户 cookies 或应用配置。`verify.ps1` 在独立临时任务目录保存 JSON 证据，容器退出后移除。

本页早期公网样本对应实施过程的镜像版本。原实现镜像 ID `sha256:9ee308b1a05a2ab2f6e94d3b6071e63916ccde43c2dc0cc7b18d65233173ca40`；2026-11-22 probe 在 namespace 内记录 `example.com → 198.18.0.32` 并按预期拒绝，因此当时 E1 未通过。当前镜像、144 项后端、Web 39/build、扩展 71、工具 8 项回归及接口和两端交互见 [S3 执行记录](../../.scratch/frameread-v1/s3-execution.md)。

DNS 切换前的运行记录，后续结果见本页末尾：

| 检查 | 实际结果 | 证据 |
| --- | --- | --- |
| SourceService、SourceNetworkPolicy、PublicSourceHttp | 成员确认、脱敏、目录、逐跳 DNS/HTTP、期限与不可提高资源上限检查通过，共 15 项、0 失败、0 跳过 | `tmp/s2-verification/s3-source-ceilings.log` |
| `BoundedSourceRuntimeTest`，设置 `SOURCE_RUNTIME_TEST_IMAGE=frameread-source:2026.10.26` | 实际 Java 执行器的 30 秒来源期限触发 `SOURCE_TIMEOUT / RESOLUTION`，确认容器停止，无视频发布，整个调用 37.38 秒，包含退出与回收 | 同上，共 15 项、0 失败、0 跳过 |
| `verify.ps1` 的实际网络 probe | 公网 IPv4 TCP 可达；回环、私网、元数据地址、IPv6 被阻断；Python 子进程和 FFmpeg 继承阻断 | 临时目录 `frameread-source-proof-923de58c-22cc-4c10-aa3a-7836e8ab2f51` |
| 增强 probe，要求 `example.com` DNS 返回公网地址 | 失败，`public_dns=false`；其余网络/子进程阻断仍符合预期 | 临时目录 `frameread-source-proof-b3e3126b-35a4-4e65-a4e8-28016dd0366d` |
| 普通 Docker DNS 对照 | `example.com` 返回 `198.18.0.32`，属于必须拒绝的保留网段 | `docker run --rm --entrypoint python ... socket.getaddrinfo(...)` 的本次工具输出 |
| YouTube `BaW_jenozKc` 实际 inspect | 未通过，未形成可发布来源 | 临时目录 `frameread-source-proof-7ce00c99-7ba3-413c-bc9c-2567f5c8f2ec` |
| Bilibili `BV17x411w7KC?p=1` 实际 inspect | `SOURCE_RESOLUTION_FAILED`，未知错误未冒称平台权限限制 | 临时目录 `frameread-source-proof-e7212203-eb3c-46ae-b655-340b2d9dbc63` |
| W3Schools `mov_bbb.mp4` 实际 download | `MEDIA_DOWNLOAD_FAILED`，未发布视频 | 临时目录 `frameread-source-proof-573daefc-7a49-4926-9c74-b01693c24375` |

最初 Java 受限执行器检查暴露 Windows Docker CLI 管道 EOF 等待问题，现改为读取当前可用字节并按绝对期限等待进程；修复后真实执行器测试通过。失败检查遗留的三个仅创建未运行的容器已按准确名称移除。

续验已直接运行新镜像 `frameread-source:s3-20261122`，ID `sha256:3407c0712c112bdf4af16d775f197b2532521eb52acf0dc08a73e80a831ffab0`，不覆盖生产 runtime 源码。入口为 `verify-boundary.py --image frameread-source:s3-20261122`，5 个独立容器覆盖受控网络、脱组进程树、权限、超时、日志、元数据和任务空间拒绝，全部按预期退出并移除。最新网络结果包含移除过滤表后的可达正对照，恢复生产规则后各目标均被拒绝。2 GiB 文件大小限制通过；6 GiB 是稀疏逻辑计量加缩小预算监控，不是全量物理下载。最终证据 `tmp/s3-boundary/positive-control-final-20261122/evidence.json`。

此前进程树夹具复现父进程缺 KILL/SYS_PTRACE 以及孤儿回收竞态，已修复并用新镜像复测。降权 worker 的 CapEff/CapPrm 实测为 0，NoNewPrivs 为 1。受控重定向、清单片段、DNS 重绑定、DNAT 后私网目标均被拒绝；这些夹具不代表平台成功。

独立审查发现原网络夹具缺少部分目标的可达对照，已补监听服务和无过滤正例，保留失败记录 `tmp/s3-boundary/positive-control-red/`。另修复验证容器删除结果不明时误报清理完成的问题，Docker 边界回归先红后绿；镜像内单元回归共 5 项通过。

用户通知已切换 redir-host 后，2026-11-22 使用新镜像执行 `./scripts/source-runtime/verify.ps1 -Image frameread-source:s3-20261122 -Mode probe -Seconds 60` 通过：`public=true`、`public_dns=true`，私网/回环/metadata/IPv6 及子进程/FFmpeg 阻断保持生效。DNS 返回公网地址，不再为 `198.18.x.x`；证据 `tmp/s3-verification/redir-host-public-probe.log` 与临时目录 `frameread-source-proof-622c02e9-de28-4dc9-b8c1-df0838f75fd0`。Agent 未修改全局网络或放行 Fake-IP。

| DNS 切换后的真实样本 | 实际结果 | 证据 |
| --- | --- | --- |
| `https://www.w3schools.com/html/mov_bbb.mp4` | 工具下载和实际 API 保存成功；对象 788493 字节、MP4 头及数据库 SHA-256 一致 | `tmp/s3-verification/live-byte-evidence.json` |
| `https://www.youtube.com/watch?v=jNQXAC9IVRw` 与 `https://youtu.be/jNQXAC9IVRw` | 实际 API/扩展保存成功；成员 `jNQXAC9IVRw`、19 秒、对象 744412 字节、摘要一致 | `live-byte-evidence.json`、`live-short-evidence.json`，均在上述忽略目录 |
| `https://www.bilibili.com/video/BV17x411w7KC` / `?p=1` | Java 可确认成员，工具 inspect 为 `BV17x411w7KC_p1`、199.4 秒；download 返回 HTTP 567，API 为 503/MEDIA_DOWNLOAD_FAILED/DOWNLOAD，未知错误未归为平台权限限制 | `live-bilibili-default.json`、`bilibili-diagnostic-9462b47be7/`、`bilibili-real-download-a7d8bbac62/` |
| 旧 YouTube 样本 `BaW_jenozKc` | DNS 恢复后仍被工具报告 unavailable；换用上述实际可获取视频验证，未将旧样本记为成功 | `redir-youtube-error-49781f3226/` |

以上是首次 DNS 恢复后的记录。后续真实样本暴露并修复了三处问题：`/zh-Hans/video/` 输入不被识别、无关大型字幕材料误触发元数据限额、CDN 普通 GET 返回 567。最终实现保持已有成员、安全和资源边界，只对已观察路径兼容、7 字段投影校验和原生 4 MiB HTTP Range 作必要调整。

最终镜像为 `frameread-source:s3-20261122-final`，ID `sha256:2960ebcfd29fec595395a021129203a1127e6d25b309583a90445338ad4d2e99`。工具 8 项、5 组受控边界、Java→Docker focused 均通过，分别见 `tmp/s3-verification/source-final-tests.log`、`tmp/s3-boundary/source-final-20261122/evidence.json`、`tmp/s3-verification/source-final-java-docker.log`。中间镜像较高并发下的结算断言失败另留记录，未改断言或冒称全程全绿。

用户重新应用 redir-host、实际 DNS 恢复公网后，原始 Bili P2/P3、av 缺省 P1 及自行找到的真实 `b23.tv/XAt3NMR` 均经正式 API 保存。P1/P2/P3 文件实际时长为 389.14/393.51/433.84 秒，与平台 390/394/434 秒相符；实际字节和数据库 SHA-256 一致。Web 验证成功响应丢失后的手选核对，真实 unpacked MV3 验证活动标签页抓取原始 P3。用户 Shorts 和 youtu.be 样本也已成功；详细输入、对象大小、截图与证据路径统一见执行记录，不再向用户索取特殊格式。

附 list 单视频由实际页面链接取得，最终正式 API 只保存 `9vKqVkMQHKk` 一个成员，1010 秒；文件实际 1009.812608 秒、37030589 字节、摘要一致。最终 8 媒体跨重启的来源和对象摘要不变，删除后来源及原对象均 404，墓碑清理 DONE；17 条未发布记录 CLOSED/DONE，来源/边界容器无遗留。完整证据与失败样本统一见执行记录。

独立 Linux 复现按用户要求留到最终全功能部署，SPEC §8.3 允许本机实测等价边界，不增加 S3 门禁。6 GiB 是稀疏计量和缩小预算验证，未运行全量物理传输；侧栏外壳工具栏点击未测。未知 PUT 保持责任，不能将未确认结算写为 DONE。
