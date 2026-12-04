import hashlib
import inspect
import io
import json
import os
import pathlib
import sys
import tempfile
import time
from unittest.mock import patch

import source_worker_impl as worker
from http_budget import BoundedYoutubeDL
from yt_dlp.downloader.http import HttpFD
from yt_dlp.networking.common import Response

BASE = "http://93.184.216.34:18080"


class ObservedDownloader(BoundedYoutubeDL):
    def __init__(self, *arguments, **kwargs):
        self.native_size_events = []
        super().__init__(*arguments, **kwargs)

    def to_screen(self, message, *arguments, **kwargs):
        if "File is larger than max-filesize" in message:
            frame = inspect.currentframe().f_back
            native = frame.f_back
            try:
                # 仅观察固定 HttpFD 原生拒绝分支，不根据通用错误文案判断业务原因。
                if (isinstance(frame.f_locals.get("self"), HttpFD)
                        and native.f_code.co_filename == inspect.getsourcefile(HttpFD.real_download)
                        and native.f_code.co_name == "download"):
                    actual = native.f_locals.get("data_len")
                    limit = native.f_locals.get("max_data_len")
                    if isinstance(actual, int) and isinstance(limit, int) and actual > limit:
                        self.native_size_events.append({"nativeFunction": "HttpFD.real_download.download",
                                                       "observedBytes": actual, "maxBytes": limit,
                                                       "message": message,
                                                       "nativeSourceSha256": hashlib.sha256(
                                                           pathlib.Path(native.f_code.co_filename).read_bytes()).hexdigest()})
            finally:
                del native, frame
        return super().to_screen(message, *arguments, **kwargs)


def publish(path, value):
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(value), encoding="utf-8")
    temporary.replace(path)


def used_bytes():
    # 生产任务根只允许降权 worker 穿过，不允许枚举；显式统计其协议文件和私有 scratch。
    paths = [path for base in (pathlib.Path("/work"), pathlib.Path("/task/work")) for path in base.rglob("*")]
    paths.extend(pathlib.Path("/task") / name for name in
                 ("source-request.json", "source-result.json", "executor-container")
                 if (pathlib.Path("/task") / name).is_file())
    if any(path.is_symlink() for path in paths):
        raise RuntimeError("unexpected fixture symlink")
    return sum(path.stat().st_size for path in paths if path.is_file())


def file_proof(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        os.fsync(source.fileno())
        while block := source.read(1024 * 1024):
            digest.update(block)
    stat = path.stat()
    return {"path": str(path), "bytes": stat.st_size, "allocatedBytes": stat.st_blocks * 512,
            "sha256": digest.hexdigest()}


def task_pressure(request):
    baseline = used_bytes()
    sizes = [1536 * 1024 ** 2] * 3
    sizes.append(request["taskMaxBytes"] - baseline - sum(sizes))
    if not all(0 < size <= request["finalMaxBytes"] for size in sizes):
        raise RuntimeError("invalid physical fixture sizes")
    proofs = []
    with BoundedYoutubeDL({"quiet": True, "proxy": "", "ignoreconfig": True},
                          http_seconds=request["httpSeconds"]) as downloader:
        for index, size in enumerate(sizes):
            path = pathlib.Path("/work" if index < 2 else "/task/work") / f"physical-{index}.bin"
            digest = hashlib.sha256()
            offset = 0
            with path.open("wb") as output:
                while offset < size:
                    count = min(4 * 1024 ** 2, size - offset)
                    with downloader.urlopen(f"{BASE}/bytes?size={count}&offset={offset}") as response:
                        received = 0
                        while block := response.read(min(1024 * 1024, count - received)):
                            output.write(block)
                            digest.update(block)
                            received += len(block)
                            if received == count:
                                break
                    if received != count:
                        raise RuntimeError("short fixture response")
                    offset += received
                output.flush()
                os.fsync(output.fileno())
            proof = file_proof(path)
            if proof["sha256"] != digest.hexdigest():
                raise RuntimeError("physical task write/readback hash mismatch")
            proofs.append(proof)
    if used_bytes() != request["taskMaxBytes"] or any(item["allocatedBytes"] < item["bytes"] for item in proofs):
        raise RuntimeError("physical task checkpoint mismatch")
    checkpoint = {"baselineBytes": baseline, "usedBytes": used_bytes(), "files": proofs,
                  "workerPid": os.getpid(), "physicalPayloadBytes": sum(sizes)}
    publish(pathlib.Path("/tmp/physical-checkpoint.json"), checkpoint)
    while not pathlib.Path("/tmp/physical-release").exists():
        if time.time() * 1000 >= request["deadline"]:
            raise RuntimeError("physical checkpoint release timed out")
        time.sleep(0.1)
    try:
        with path.open("ab") as output:
            output.write(b"x")
            output.flush()
            os.fsync(output.fileno())
        publish(pathlib.Path("/tmp/physical-after-limit.json"), {"usedBytes": used_bytes()})
    finally:
        # 追加或现场记录失败也不能自行退出，避免普通失败冒充监控终止。
        # 监控失效必须暴露为生产 SOURCE_TIMEOUT 或验收侧 timeout。
        while True:
            time.sleep(60)


def main():
    request = json.loads(pathlib.Path("/work/request.json").read_text(encoding="utf-8"))
    pathlib.Path("/tmp/physical-worker-ready").touch()
    ready = pathlib.Path("/tmp/physical-origin.json")
    while not ready.exists():
        if pathlib.Path("/tmp/physical-origin-failure.json").exists():
            raise RuntimeError("physical origin setup failed; see retained origin evidence")
        if time.time() * 1000 >= request["deadline"]:
            raise RuntimeError("physical origin not ready")
        time.sleep(0.1)
    origin = json.loads(ready.read_text(encoding="utf-8"))
    if request["fixtureCase"] == "task":
        task_pressure(request)
        return

    class FixtureDownloader(ObservedDownloader):
        def __init__(self, options, **kwargs):
            options["postprocessor_hooks"] = [lambda event: events.append(
                {key: event.get(key) for key in ("status", "postprocessor")})]
            super().__init__(options, **kwargs)
            downloaders.append(self)

        def extract_info(self, url, download=False, **kwargs):
            if download:
                raise AssertionError("fixture extraction must remain metadata only")
            if request["fixtureCase"] in {"merge", "maximum-merge"}:
                large = request["fixtureCase"] == "maximum-merge"
                formats = [{"format_id": "video", "url": BASE + ("/maximum-video.mp4" if large else "/merge-video.mp4"), "ext": "mp4",
                            "vcodec": "avc1", "acodec": "none", "height": 720 if large else 16,
                            "filesize": origin["maximumBytes"] if large else origin["videoBytes"]},
                           {"format_id": "audio", "url": BASE + "/merge-audio.m4a", "ext": "m4a",
                            "vcodec": "none", "acodec": "mp4a", "filesize": origin["audioBytes"]}]
            else:
                size = request["finalMaxBytes"] + (1 if request["fixtureCase"] == "oversize" else 0)
                formats = [{"format_id": "progressive", "url": f"{BASE}/video.mp4?size={size}",
                            "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 16,
                            "filesize": size}]
                if request["fixtureCase"] == "oversize":
                    # 不支持 Range 的受控原点让原生 HttpFD 直接检查完整 Content-Length。
                    formats[0]["url"] += "&range=0"
            return {"id": "physical-fixture", "title": "Controlled physical payload",
                    "webpage_url": url, "formats": formats}

    events = []
    downloaders = []
    worker.BoundedYoutubeDL = FixtureDownloader
    worker.main()
    result = json.loads(pathlib.Path("/work/worker-result.json").read_text(encoding="utf-8"))
    scratch = pathlib.Path(request.get("scratchDirectory", "/work"))
    proof = {"workerResult": result, "postprocessors": events,
             "nativeSizeRejections": [event for downloader in downloaders for event in downloader.native_size_events],
             "files": [file_proof(path) for path in scratch.glob("video.*")
                                               if path.is_file() and not path.is_symlink()]}
    if request["fixtureCase"] == "maximum-merge":
        space = os.statvfs(scratch)
        proof["workFreeBytes"] = space.f_bavail * space.f_frsize
        proof["noSpaceDiagnostic"] = b"no space left on device" in pathlib.Path("/work/tool.log").read_bytes().lower()
    publish(pathlib.Path("/tmp/physical-worker-proof.json"), proof)
    # 给验收侧留出读取 tmpfs 证据的时间，容器退出后它们即不可访问。
    while not pathlib.Path("/tmp/physical-release").exists():
        if time.time() * 1000 >= request["deadline"]:
            raise RuntimeError("physical result release timed out")
        time.sleep(0.1)


def self_test():
    maximum = 2 * 1024 ** 3
    with tempfile.TemporaryDirectory() as directory, ObservedDownloader(
            {"quiet": True, "proxy": "", "max_filesize": maximum, "http_chunk_size": 4 * 1024 ** 2,
             "continuedl": False, "retries": 0}, http_seconds=30) as downloader:
        target = pathlib.Path(directory) / "must-not-exist.mp4"
        response = Response(io.BytesIO(), BASE + "/video.mp4", {"Content-Length": str(maximum + 1)}, 200)
        with patch.object(downloader, "urlopen", return_value=response):
            assert HttpFD(downloader, downloader.params).real_download(str(target), {"url": BASE + "/video.mp4"}) is False
        assert not target.exists()
        assert len(downloader.native_size_events) == 1
        assert downloader.native_size_events[0]["observedBytes"] == maximum + 1
        assert downloader.native_size_events[0]["maxBytes"] == maximum
        downloader.native_size_events.clear()
        with patch.object(downloader, "urlopen", side_effect=OSError("controlled connection failure")):
            try:
                HttpFD(downloader, downloader.params).real_download(str(target), {"url": BASE + "/video.mp4"})
            except OSError:
                pass
            else:
                raise AssertionError("connection failure was not surfaced")
        assert not downloader.native_size_events
    print(json.dumps({"nativeSizeObservationSelfTest": True, "formalPhysicalLoadExecuted": False}))


if __name__ == "__main__":
    self_test() if sys.argv[1:] == ["--self-test"] else main()
