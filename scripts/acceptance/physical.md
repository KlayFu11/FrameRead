# 受控物理负载入口

本入口只证明专用 Engine 中实际执行的受控网络、工具和预算行为，不证明 Bilibili/YouTube 下载或完整 S12 通过。预算保持单文件 2 GiB、任务 6 GiB、容器内存 6g、2 CPU 和 `/work` tmpfs `4 GiB - 16 MiB`。不提供缩小正式负载的参数。

在 `FrameRead-S12` 的 Linux checkout 中，先构建当前生产来源镜像。夹具构建使用本地稳定标签 `frameread-source:s12`，构建前后均核对它仍指向本次固定生产 ID。该步骤要求本实例没有并发改写此标签的构建；标签本身不提供不可变保证。不要把 `sha256:imageID` 直接传给 Dockerfile `FROM`，本实例的 BuildKit 会把它解释为仓库名并尝试拉取。夹具不用于应用的 `SOURCE_RUNTIME_IMAGE`：

```bash
(
set -eu
export DOCKER_HOST=unix:///var/run/docker.sock
unset DOCKER_CONTEXT
export DOCKER_CONFIG="$PWD/runtime/s12/docker-config"
S12_EXPECTED_SOURCE_ID='sha256:66d07eafaa56443bbd01e157cd7474d56d83960227d76eaebd64e864955dfa41'
test "$(docker image inspect frameread-source:s12 --format '{{.Id}}')" = "$S12_EXPECTED_SOURCE_ID"
docker build --pull=false -f scripts/source-runtime/fixtures/physical.Dockerfile --build-arg SOURCE_RUNTIME_IMAGE=frameread-source:s12 -t frameread-source:s12-physical .
test "$(docker image inspect frameread-source:s12 --format '{{.Id}}')" = "$S12_EXPECTED_SOURCE_ID"
docker info --format '{{.ID}}'
python3 scripts/acceptance/physical.py runtime/s12/physical-RUN_ID --engine-id EXACT_ENGINE_ID --denied-network DEPLOYMENT_CIDR
)
```

将 Engine ID 和部署保留网段替换为本实例实测值，不能照抄旧实例。上面的生产 ID 是本次固定基线；如果重建生产镜像得到不同 ID，应重新确认基线、更新核对值并重建夹具，不能只因标签相同而复用。子 shell 中的任一步失败都会停止后续构建或验收。入口只连接本地 Unix socket，并核对显式 Engine ID。逐容器继续核对当前 checkout 的生产 runtime、worker、HTTP 期限、FFmpeg 包装器及两个夹具文件摘要。每例独立容器，以唯一名称、ID 和运行 label 核对清理身份；失败保留任务目录、原始分类和已采集证据。它不修改宿主网络、其他容器、全局 WSL 限额或生产预算。

五个用例可用 `--case` 单独执行：

- `merge`：实际生产 worker 下载两个小轨道并经 yt-dlp `Merger` 调用生产 FFmpeg 包装器；核对完成 hook、ffprobe、工作区和导出文件摘要，以及交接结果保留业务层必需的来源 `metadata.id`。这不是 2 GiB 合并证据。
- `maximum-merge`：生成接近 2 GiB、合并后仍保留的实际 H.264 数据包轨道，分轨全部下载并由生产 Merger 合并；核对实体分配、传输和输出摘要、音视频流及固定上限。原点内容为受控编码数据，不能据此推导真实长视频解码复杂度。
- `progressive`：合法小 MP4 后接显式 `free` box，总长恰好 2 GiB。服务器逐块发送全部实体字节，下载器真实 Range 下载，ffprobe 核验实际视频流；核对 origin 生成内容、工作区与导出摘要，以及 `st_blocks` 物理分配。填充不模拟长视频编码复杂度。
- `oversize`：声明 2 GiB + 1 的同类 MP4，受控原点以非 Range 响应提供完整 `Content-Length`。必须观察到固定 yt-dlp `HttpFD.real_download.download` 原生体积拒绝分支及其实际 `data_len`、`max_data_len` 和源码摘要，且不导出。最终签收同时要求 `MEDIA_TOO_LARGE` 与原生拒绝证明，普通连接失败或 `MEDIA_DOWNLOAD_FAILED` 不计通过。不能把提前拒绝写成完整超限文件已经传输。原样保留实际 `reason`、`failureType` 和 origin 发送计数，历史通用错误不能升级为通过。
- `task`：由明确替换的故障 worker 使用真实 `BoundedYoutubeDL.urlopen` 分块实传，向 `/work` 和磁盘任务 scratch `/task/work` 各写约 3 GiB，四个文件均不超过 2 GiB。包含现存请求等开销后精确达到 6 GiB，核对每个文件物理分配及内容摘要，保持进程存活并确认没有被拒绝；随后向 `/task/work` 磁盘文件真实追加 1 字节，验证生产 supervisor 返回 `SOURCE_FETCH_UNAVAILABLE` 并停止。此例不是生产平台提取、下载或合并流程的完整任务。

任务超限后 worker 持续存活，不设自行报错退出的计时器。若生产任务监控没有终止它，生产截止得到的 `SOURCE_TIMEOUT` 或验收侧 timeout 必须判失败，不能当作预算门禁通过。

网络原点在本测试容器中另建 namespace，以既有边界测试采用的公共地址作为受控目标。仅在生产 `configure` 和 nftables 完成后加入本容器测试路由，降权 worker 等待原点就绪后再访问；生产过滤规则保持生效。原点没有外部平台请求，夹具只替换提取元信息，生产下载器、期限、ffprobe 和 supervisor 保持实际运行。任务压力例的 worker 替换另行声明。

输出保留 `evidence.json`、每例 `case-evidence.json`、`live-evidence.json`、容器输出，以及每例 `task/` 下的原始 source result 和导出文件。验收侧证据写在挂载目录之外，避免改变被测任务预算。`live-evidence.json` 包含 origin 的实际写出事件、工作区证明与 cgroup 采样；socket 写出量不等同客户端落盘量，摘要和文件分配用于交叉验证。采样不是全进程绝对峰值，失败缺失的现场证据保持缺失。不会自动删除多 GiB 的失败证据。

生产下载与合并使用任务内磁盘 scratch，控制请求和日志仍在固定 `/work` tmpfs；输入、合并输出和交接仍受同一 6 GiB 总量约束，最终文件以同文件系统移动交接。资源不足、OOM、读写/HTTP 期限失败均保留实际结果，不降负载重标通过。各用例只有实际断言通过才可签收。
