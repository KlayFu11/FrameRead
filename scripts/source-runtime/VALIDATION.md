# Source 运行证据，2026-11-22

结论：来源单元/HTTP 接缝与真实 Java→Docker 超时停止检查通过。网络阻断的实际探针已验证；DNS 不能提供真实公网目标，双平台实际获取尚未通过，E1 与 G-S 完整运行出口均未标通过。

环境：Windows、Docker Desktop Linux Engine `29.9.2`，镜像内 Python `3.12.16`、`yt-dlp 2026.10.26`。镜像由本目录 Dockerfile 构建，运行时未挂载用户 cookies 或应用配置。`verify.ps1` 在独立临时任务目录保存 JSON 证据，容器退出后移除。

本页早期公网样本对应实施过程的镜像版本。原实现镜像 ID `sha256:9ee308b1a05a2ab2f6e94d3b6071e63916ccde43c2dc0cc7b18d65233173ca40`；2026-11-22 probe 在 namespace 内直接记录 `example.com → 198.18.0.32`，拒绝网段保持生效，E1 未通过。证据目录 `frameread-source-proof-93e0bea8-9bbc-4c75-a485-68e930b4bd14`。当前镜像、143 项后端及工具 5 项回归、接口和两端交互结果见 [S3 执行记录](../../.scratch/frameread-v1/s3-execution.md)。

已运行：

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

尚需运行：用户通知 Clash DNS 切换完成后，新镜像公网 probe、YouTube/Bilibili 各入口和分 P、通用公网来源真实下载及 API/两端贯通。当前 Docker DNS 的 Fake-IP 与 Clash 运行配置相符，用户选择临时切 redir-host，Agent 未修改全局网络。独立 Linux 复现按用户要求留到最终全功能部署；SPEC §8.3 允许本机实测等价边界，不因该延期增加 S3 门禁。6 GiB 物理全量传输仍未运行。
