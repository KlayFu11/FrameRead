# S12 独立复现执行记录

2026-11-27，进行中。冻结依据为 [S12 对齐](s12-alignment.md)、[协议](s12/spec.md)和[实施计划](s12/task_plan.md)。工程阶段提交 `f38b476` 已同步至独立 Linux checkout；尚未达到功能工程完成条件，未执行 S11 提交、合并或 worktree 移除，未 push。

## 实例与版本

- 专用 `FrameRead-S12`，Ubuntu 24.04.5 LTS，WSL2 内核 `6.6.87.2-microsoft-standard-WSL2`；Linux checkout `/root/frameread-s12`。官方发行版资产 SHA256 `bb415d824822c4b878125729af451a5d18fb13d1cf5cbed9a7393ad64ac6039e`。
- 独立 Docker Engine `29.1.3`，ID `929729e8-e0d2-4d8c-a802-b97b8753e7f8`，root `/var/lib/docker`，socket `/var/run/docker.sock`；Compose `2.40.3`，project `frameread-s12`。不复用 Docker Desktop 容器、socket 或业务数据。
- JDK 21、Node 22.23.5、Python 3.12、FFmpeg/ffprobe 6.1.1、Tesseract 5.3.4（eng/chi_sim）。Node 官方资产 SHA256 `cdeb8670a0c81f51b4dc4ac61919f9b1ad917b304bf8221eb939570663d240f8`。
- 有效内存 `8127672320` 字节，20 个 CPU，swap 2 GiB，均为 WSL 当前实际值，不表示独占限额。未改全局 WSL 配置、默认发行版或停止其他工作负载；峰值资源仍待测。
- `.env` 权限 600，设施密码全新，只复用已有供应商配置。拒绝网络登记当前网关 `172.27.192.1/32` 及 DNS 地址 `10.255.255.254/32`；生产来源边界还自动拒绝私网、直连网络及容器网关，正式边界测试待运行。

## 已运行检查

| 检查 | 结果与边界 |
| --- | --- |
| Web 默认测试与构建 | Windows 及独立 Linux checkout 均 82/82、零跳过，build 成功；不代表浏览器操作通过。 |
| 扩展默认测试 | Windows 84/84、零跳过；新实例真实 MV3 尚未运行。 |
| 后端默认测试 | Windows 450 项，383 执行通过、67 跳过、0失败错误；设施开关尚未在专用实例执行，不能称全量通过。 |
| 工程 CLI | 专用 Linux 19/19，零跳过；包含真实 Linux 进程及受控 Docker/应用替身，不证明业务链路。 |
| 私有配置生成 | 专用 Linux 4/4；覆盖原供应商回退、显式键、值内 `#`、引用、生成密码与不覆盖既存配置。 |
| 中间件启动 | 六个专用服务已启动，MySQL/Redis health、Qdrant/MinIO 探针、Broker 注册及两个专用主题创建通过。 |
| Windows → WSL MinIO | `curl.exe --noproxy '*' http://127.0.0.1:19000/minio/health/live` 返回 200；仅证明入口可达，签名播放仍待浏览器。 |
| MinIO 构建 | Quay 固定仓库返回 401。通过新 Linux 构建入口使用同版本官方二进制，固定 SHA256 `7c5bd8512c6e966455b1d198209358b2d191c77a83ab377c4073281065fb855f`，实际版本 `RELEASE.2025-09-07T16-13-09Z`；使用仓库原 Dockerfile。 |
| 独立双轴审查 | Standards 未发现未解决问题；Spec 发现并修复 Docker 目标被二次配置覆盖、供应商回退被空键屏蔽、运行中重建混淆产物身份三项。修复有回归，不代替运行验收。 |

原始本机日志位于仓库忽略目录 `tmp/s12-bootstrap/`，包括 `linux-backend-build.log`、`minio-build.log`、`infrastructure-up.log`；Linux 中后续正式运行证据留在本 checkout 的 `runtime/s12/`。私有会话文件和配置不进入 Git。

## 样本与当前缺口

本地样本来自现有真实视频，从 90 秒处以 stream copy 截取约 65 秒，未合成声音或画面。原件 SHA256 `a4dcef8d750e1f5fc74a5f43a32a51e17e904ef18e9b59905fa6fead1b9acee0`；截取样本 SHA256 `3586a3dac8cc44eb5f7d5ec50f366fcce1c02aeb77762341515d4520fed8256a`。仅用于短主链，不代表 2 GiB/6 GiB 物理负载通过。

Bilibili 新调查的公开人工 CC 样本 `BV1Wy4y167Z9`（cid `254959398`）与 `BV1Zc47zfET4`（cid `32963757971`），匿名 view/player 均返回 code 0，但字幕候选为 0，`need_login_subtitle=true`。这些是样本可用性调查，不是目标实例 fresh 字幕证据。当前 Bilibili 字幕入口未消费 `YTDLP_COOKIES`；配置旧变量不会使该入口带登录态。是否增加可选本地登录态配置已向用户澄清，依赖该决定的部分等待答复。

| A3 | 当前专用实例证据状态 |
| --- | --- |
| A3-01～A3-08 | 正式业务验收待运行；来源样本调查不替代平台和权限证据。 |
| A3-09 | 双平台 fresh 字幕全链未通过，Bilibili 当前样本要求登录。 |
| A3-10～A3-18 | 正常旅程、材料、四模式、恢复、导出和真实 MV3 待运行。 |
| A3-19 | 工程入口测试和设施准备已完成部分；目标来源边界、兼容迁移及故障证据待运行。 |
| A3-20 | 自动化和 Web build 已通过部分；真实 Web/MV3、签名播放和三层重启未通过。 |
| A3-21 | D1 后置独立跟踪，未执行，不阻塞功能工程验收。 |
| A3-22 | 性能与峰值资源未测量；不作优化收益结论。 |

上述缺项继续保留原模块所有权。只有 A3-01～A3-20、A3-22 对最终基线有适用证据且无阻断问题后，才能执行用户授权的 S11 提交、S12 合并与指定 worktree 清理。
