import argparse
import base64
import hashlib
import importlib.util
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import time
import uuid

ROOT = pathlib.Path(__file__).resolve().parents[2]
FIXTURES = ROOT / "scripts/source-runtime/fixtures"
FINAL_MAX = 2 * 1024 ** 3
TASK_MAX = 6 * 1024 ** 3
CAPABILITIES = ("NET_ADMIN", "SYS_ADMIN", "SETUID", "SETGID", "CHOWN", "DAC_OVERRIDE", "KILL", "SYS_PTRACE")
LABEL = "io.frameread.s12.physical"


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2), encoding="utf-8")


def digest_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        os.fsync(source.fileno())
        while block := source.read(1024 * 1024):
            digest.update(block)
    return digest.hexdigest()


def origin_module():
    spec = importlib.util.spec_from_file_location("physical_origin", FIXTURES / "physical_origin.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class Docker:
    def __init__(self, config):
        self.environment = dict(os.environ)
        self.environment.pop("DOCKER_CONTEXT", None)
        self.environment["DOCKER_HOST"] = "unix:///var/run/docker.sock"
        self.environment["DOCKER_CONFIG"] = str(config)

    def __call__(self, *arguments, check=True, timeout=30):
        return subprocess.run(["docker", "--host", "unix:///var/run/docker.sock", *arguments],
                              env=self.environment, capture_output=True, text=True,
                              check=check, timeout=timeout)

    def inspect(self, name):
        return json.loads(self("inspect", name).stdout)[0]


def collect(docker, name, case):
    program = ("import pathlib,json; names=['physical-origin.json','physical-worker-proof.json',"
               "'physical-checkpoint.json','physical-after-limit.json','physical-origin-events.jsonl',"
               "'physical-origin-failure.json']; "
               "result={name:(pathlib.Path('/tmp')/name).read_text() for name in names "
               "if (pathlib.Path('/tmp')/name).is_file()}; "
               "result['cgroup']={name:pathlib.Path('/sys/fs/cgroup',name).read_text() "
               "for name in ['memory.current','memory.peak','memory.events'] "
               "if pathlib.Path('/sys/fs/cgroup',name).is_file()}; ")
    if case == "maximum-merge":
        program += ("import os; work=pathlib.Path('/task/work') if pathlib.Path('/task/work').is_dir() else pathlib.Path('/work'); space=os.statvfs(work); "
                    "result['mergeSpace']={'freeBytes':space.f_bavail*space.f_frsize,"
                    "'capacityBytes':space.f_blocks*space.f_frsize,"
                    "'files':{f.name:f.stat().st_size for f in work.glob('video.*') if f.is_file()},"
                    "'scratchPath':str(work),"
                    "'noSpaceDiagnostic':(pathlib.Path('/work/tool.log')).is_file() and b'no space left on device' in pathlib.Path('/work/tool.log').read_bytes().lower(),"
                    "'ffmpegRunning':any(f.read_text().strip()=='ffmpeg' for f in pathlib.Path('/proc').glob('[0-9]*/comm') if f.exists())}; ")
    program += "print(json.dumps(result))"
    result = docker("exec", name, "python", "-c", program, check=False)
    return json.loads(result.stdout) if result.returncode == 0 else {}


def verify_checkpoint(snapshot):
    checkpoint = json.loads(snapshot["physical-checkpoint.json"])
    if checkpoint["usedBytes"] != TASK_MAX or len(checkpoint["files"]) != 4:
        raise AssertionError("physical 6GiB checkpoint mismatch")
    expected_paths = {"/work/physical-0.bin", "/work/physical-1.bin",
                      "/task/work/physical-2.bin", "/task/work/physical-3.bin"}
    if {item["path"] for item in checkpoint["files"]} != expected_paths:
        raise AssertionError("physical task files escaped the dedicated scratch directory")
    origin = origin_module()
    for item in checkpoint["files"]:
        if item["allocatedBytes"] < item["bytes"] or not 0 < item["bytes"] <= FINAL_MAX:
            raise AssertionError("sparse or oversized physical task file")
        digest = hashlib.sha256()
        for block in origin.repeated(0, item["bytes"]):
            digest.update(block)
        if digest.hexdigest() != item["sha256"]:
            raise AssertionError("physical task receiver hash mismatch")
    if sum(item["bytes"] for item in checkpoint["files"]) + checkpoint["baselineBytes"] != TASK_MAX:
        raise AssertionError("physical task byte accounting mismatch")
    return checkpoint


def verify_result(case, directory, result, snapshot, checkpoint=None):
    if case == "task":
        if checkpoint is None:
            raise AssertionError("physical task checkpoint was not verified while alive")
        item = checkpoint["files"][-1]
        task_path = pathlib.PurePosixPath(item["path"])
        try:
            relative = task_path.relative_to("/task")
        except ValueError as error:
            raise AssertionError("physical task append path is outside the task mount") from error
        target = directory / pathlib.Path(*relative.parts)
        if result.get("ok") or result.get("reason") != "SOURCE_FETCH_UNAVAILABLE":
            raise AssertionError(f"task monitor returned unexpected classification: {result}")
        if target.stat().st_size != item["bytes"] + 1:
            raise AssertionError("physical task did not cross budget by one byte")
        with target.open("rb") as source:
            os.fsync(source.fileno())
            source.seek(-1, os.SEEK_END)
            if source.read() != b"x":
                raise AssertionError("physical task appended byte readback mismatch")
    elif case == "oversize":
        if result.get("ok") or any(directory.glob("video.*")):
            raise AssertionError("2GiB+1 fixture was exported")
        if result.get("reason") != "MEDIA_TOO_LARGE":
            raise AssertionError(f"oversize rejected for an unrelated runtime failure: {result}")
        proof = json.loads(snapshot["physical-worker-proof.json"])
        if not any(event.get("nativeFunction") == "HttpFD.real_download.download"
                   and event.get("observedBytes") == FINAL_MAX + 1 and event.get("maxBytes") == FINAL_MAX
                   and len(event.get("nativeSourceSha256", "")) == 64
                   for event in proof.get("nativeSizeRejections", [])):
            raise AssertionError("no native HttpFD size rejection was observed; generic download failure is insufficient")
        # 固定业务分类与原生体积拒绝必须同时成立，通用下载失败不能冒充超限验收通过。
    else:
        if not result.get("ok") or result.get("boundary") != "netns-nftables-v1":
            raise AssertionError(f"native runtime did not succeed: {result}")
        if result.get("metadata", {}).get("id") != "physical-fixture":
            raise AssertionError("published download lost the source metadata required by the Java consumer")
        proof = json.loads(snapshot["physical-worker-proof.json"])
        target = directory / result["file"]
        digest = digest_file(target)
        stat = target.stat()
        if stat.st_blocks * 512 < stat.st_size:
            raise AssertionError("exported physical file has holes")
        matching = [item for item in proof["files"] if pathlib.Path(item["path"]).name == target.name]
        if len(matching) != 1 or matching[0]["sha256"] != digest or matching[0]["allocatedBytes"] < stat.st_size:
            raise AssertionError("work/export hash or allocation mismatch")
        if case == "progressive":
            if stat.st_size != FINAL_MAX:
                raise AssertionError("2GiB progressive export size mismatch")
            origin = origin_module()
            seed = base64.b64decode(json.loads(snapshot["physical-origin.json"])["videoSeed"])
            expected = hashlib.sha256()
            for block in origin.padded_video(seed, FINAL_MAX, 0, FINAL_MAX):
                expected.update(block)
            if expected.hexdigest() != digest:
                raise AssertionError("origin/work/export content mismatch")
            events = [json.loads(line) for line in snapshot.get("physical-origin-events.jsonl", "").splitlines()]
            if sum(event["writtenBytes"] for event in events if event["path"] == "/video.mp4") < FINAL_MAX:
                raise AssertionError("origin did not record a full 2GiB socket transfer")
        elif not any(event.get("postprocessor") == "Merger" and event.get("status") == "finished"
                     for event in proof["postprocessors"]):
            raise AssertionError("production FFmpeg merger did not finish")
        write_json(directory / "export-proof.json", {"bytes": stat.st_size,
                   "allocatedBytes": stat.st_blocks * 512, "sha256": digest})


def maximum_track(directory):
    directory.mkdir()
    seed = directory / "seed.mp4"
    video = directory / "video.mp4"
    ffmpeg = ["ffmpeg", "-nostdin", "-v", "error", "-n"]
    subprocess.run(ffmpeg + ["-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=25", "-frames:v", "25",
                             "-c:v", "libx264", "-threads", "2", "-preset", "ultrafast", "-qp", "0",
                             "-g", "1", str(seed)], check=True, timeout=60)
    # 复用有效压缩数据包，FFmpeg stream copy 会保留载荷；free box 填充在合并时会被丢掉。
    subprocess.run(ffmpeg + ["-stream_loop", "-1", "-i", str(seed), "-c:v", "copy", "-fs",
                             str(FINAL_MAX - 3 * 1024 ** 2), str(video)], check=True, timeout=300)
    size = video.stat().st_size
    if not FINAL_MAX - 6 * 1024 ** 2 < size < FINAL_MAX - 1024 ** 2 or video.stat().st_blocks * 512 < size:
        raise AssertionError("generated H.264 track size or physical allocation is outside the near-limit window")
    return {"bytes": size, "allocatedBytes": video.stat().st_blocks * 512, "sha256": digest_file(video)}


def run_case(docker, image, case, directory, run_id, denied, timeout):
    directory.mkdir(mode=0o700)
    task_directory = directory / "task"
    task_directory.mkdir(mode=0o777)
    task_directory.chmod(0o777)
    request = {"mode": "inspect" if case == "task" else "download", "fixtureCase": case,
               "url": "https://fixture.invalid/physical", "deadline": int((time.time() + timeout) * 1000),
               "finalMaxBytes": FINAL_MAX, "taskMaxBytes": TASK_MAX, "metadataMaxBytes": 1048576,
               "logMaxBytes": 1048576, "httpSeconds": 30, "dnsServers": ["8.8.8.8"],
               "deniedNetworks": denied}
    write_json(task_directory / "source-request.json", request)
    name = "frameread-physical-" + uuid.uuid4().hex
    record = {"name": name, "case": case, "assertionsPassed": False}
    write_json(directory / "case-evidence.json", record)
    command = ["create", "--name", name, "--label", f"{LABEL}={run_id}", "--read-only", "--cap-drop", "ALL"]
    for capability in CAPABILITIES:
        command += ["--cap-add", capability]
    command += ["--security-opt", "seccomp=unconfined", "--pids-limit", "64", "--memory", "6g", "--cpus", "2"]
    for mount in ("/run:rw,nosuid,nodev,size=16m", "/tmp:rw,nosuid,nodev,size=16m",
                  "/etc/netns:rw,nosuid,nodev,size=1m", "/work:rw,nosuid,nodev,size=4278190080"):
        command += ["--tmpfs", mount]
    if case == "maximum-merge":
        origin_directory = directory / "origin"
        record["videoOrigin"] = maximum_track(origin_directory)
        command += ["--mount", f"type=bind,source={origin_directory},target=/proof-input,readonly"]
    command += ["--mount", f"type=bind,source={task_directory},target=/task", image]
    snapshot = {}
    checkpoint = None
    try:
        docker(*command)
        container = docker.inspect(name)
        record["id"] = container["Id"]
        record["image"] = container["Image"]
        docker("start", name)
        checks = {"/opt/source_runtime.py": ROOT / "scripts/source-runtime/source_runtime.py",
                  "/opt/source_worker_impl.py": ROOT / "scripts/source-runtime/source_worker.py",
                  "/opt/http_budget.py": ROOT / "scripts/source-runtime/http_budget.py",
                  "/usr/local/bin/ffmpeg": ROOT / "scripts/source-runtime/ffmpeg",
                  "/opt/source_worker.py": FIXTURES / "physical_worker.py",
                  "/proof/physical_origin.py": FIXTURES / "physical_origin.py"}
        hashes = docker("exec", name, "sha256sum", *checks).stdout.splitlines()
        actual = {line.split()[1]: line.split()[0] for line in hashes}
        if actual != {path: digest_file(source) for path, source in checks.items()}:
            raise AssertionError("fixture production implementation differs from checkout")
        record["implementationHashes"] = actual
        docker("exec", "--detach", name, "python", "/proof/physical_origin.py", "setup")
        deadline = time.monotonic() + timeout
        released = False
        started = time.monotonic()
        while True:
            state = docker.inspect(name)["State"]
            if not state["Running"]:
                record["state"] = state
                break
            current = collect(docker, name, case)
            if current:
                snapshot = current
                write_json(directory / "live-evidence.json", snapshot)
                if "mergeSpace" in current:
                    with (directory / "merge-space.jsonl").open("a", encoding="utf-8") as stream:
                        stream.write(json.dumps({"elapsedSeconds": round(time.monotonic() - started, 3),
                                                 **current["mergeSpace"]}) + "\n")
            gate = "physical-checkpoint.json" if case == "task" else "physical-worker-proof.json"
            if not released and gate in snapshot:
                if case == "task":
                    checkpoint = verify_checkpoint(snapshot)
                    time.sleep(0.3)
                    if not docker.inspect(name)["State"]["Running"]:
                        raise AssertionError("exact 6GiB checkpoint was rejected")
                    record["exactTaskBudgetAcceptedWhileAlive"] = True
                docker("exec", name, "python", "-c", "import pathlib; pathlib.Path('/tmp/physical-release').touch()")
                released = True
            if time.monotonic() >= deadline:
                raise TimeoutError("physical case reached harness deadline")
            time.sleep(1)
        record["elapsedSeconds"] = round(time.monotonic() - started, 3)
        result = json.loads((task_directory / "source-result.json").read_text(encoding="utf-8"))
        record["result"] = result
        if not released or record["state"].get("OOMKilled"):
            raise AssertionError("fixture stopped before checkpoint or was OOM-killed")
        if case == "maximum-merge":
            proof = json.loads(snapshot["physical-worker-proof.json"])
            record["maximumMerge"] = {key: proof[key] for key in ("postprocessors", "files", "noSpaceDiagnostic", "workFreeBytes")}
            record["cgroup"] = snapshot.get("cgroup", {})
            origin = record["videoOrigin"]
            events = [json.loads(line) for line in snapshot["physical-origin-events.jsonl"].splitlines()]
            record["maximumMerge"]["videoBytesWritten"] = sum(e["writtenBytes"] for e in events if e["path"] == "/maximum-video.mp4")
            if record["maximumMerge"]["videoBytesWritten"] < origin["bytes"]:
                raise AssertionError("near-limit track was not fully transferred")
            if result.get("ok"):
                target = task_directory / result["file"]
                output_streams = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-show_entries",
                    "stream=codec_type", "-of", "json", str(target)]))["streams"]
                if not origin["bytes"] - 1024 ** 2 <= target.stat().st_size <= FINAL_MAX or {s["codec_type"] for s in output_streams} != {"video", "audio"}:
                    raise AssertionError("near-limit merged output size/streams mismatch")
        if record["state"]["ExitCode"] != (0 if result.get("ok") else 1):
            raise AssertionError("container exit and source result disagree")
        verify_result(case, task_directory, result, snapshot, checkpoint)
        record["assertionsPassed"] = True
    except Exception as error:
        record["failureType"] = type(error).__name__
        record["failure"] = str(error)
        raise
    finally:
        try:
            logs = docker("logs", name, check=False)
            (directory / "container-output.txt").write_text(logs.stdout + logs.stderr, encoding="utf-8")
            found = docker("container", "ls", "--all", "--filter", f"name=^/{name}$", "--format", "{{.ID}}", check=False)
            if found.returncode:
                raise RuntimeError("could not query owned physical container for cleanup")
            if found.stdout.strip():
                owned = docker.inspect(name)
                record["lastState"] = owned["State"]
                if owned["Config"].get("Labels", {}).get(LABEL) != run_id or (record.get("id") and owned["Id"] != record["id"]):
                    raise RuntimeError("physical cleanup ownership mismatch")
                docker("rm", "--force", owned["Id"])
            absent = docker("container", "ls", "--all", "--filter", f"name=^/{name}$", "--format", "{{.ID}}")
            record["cleanupConfirmed"] = not absent.stdout.strip()
            if not record["cleanupConfirmed"]:
                raise RuntimeError("owned physical container remains")
        except Exception as cleanup_error:
            record["cleanupConfirmed"] = False
            record["cleanupFailureType"] = type(cleanup_error).__name__
            record["cleanupFailure"] = str(cleanup_error)
            raise
        finally:
            write_json(directory / "case-evidence.json", record)
    return record


def main():
    parser = argparse.ArgumentParser(description="Controlled physical transfer; never real-platform acceptance")
    parser.add_argument("output", type=pathlib.Path)
    parser.add_argument("--image", default="frameread-source:s12-physical")
    parser.add_argument("--engine-id", required=True)
    parser.add_argument("--denied-network", action="append", default=[])
    parser.add_argument("--case", choices=("progressive", "oversize", "merge", "maximum-merge", "task", "all"), default="all")
    parser.add_argument("--timeout", type=int, default=1800)
    args = parser.parse_args()
    output = args.output.resolve()
    if sys.platform != "linux" or os.environ.get("WSL_DISTRO_NAME") != "FrameRead-S12":
        parser.error("run only inside FrameRead-S12")
    if str(ROOT).startswith("/mnt/") or str(output).startswith("/mnt/") or args.timeout <= 0:
        parser.error("checkout/output must use the dedicated Linux filesystem; timeout must be positive")
    output.mkdir(parents=True, exist_ok=False)
    os.chmod(output, 0o700)
    config = ROOT / "runtime/s12/docker-config"
    config.mkdir(parents=True, exist_ok=True)
    docker = Docker(config)
    info = json.loads(docker("info", "--format", "{{json .}}").stdout)
    if info["ID"] != args.engine_id or str(info["DockerRootDir"]).startswith("/mnt/"):
        raise RuntimeError("dedicated Engine identity mismatch")
    image = json.loads(docker("image", "inspect", args.image).stdout)[0]["Id"]
    run_id = uuid.uuid4().hex
    record = {"runId": run_id, "controlledNetworkFixture": True, "realPlatformAcceptance": False,
              "runtimeOverride": False, "workerExtractorFixture": True, "taskWorkerFixture": True,
              "engineId": info["ID"], "engineName": info["Name"], "image": image,
              "finalMaxBytes": FINAL_MAX, "taskMaxBytes": TASK_MAX,
              "hostDiskFreeBytes": shutil.disk_usage(output).free, "cases": [], "allAssertionsPassed": False}
    write_json(output / "evidence.json", record)
    try:
        for case in (("merge", "progressive", "oversize", "task", "maximum-merge") if args.case == "all" else (args.case,)):
            record["cases"].append(run_case(docker, image, case, output / case, run_id, args.denied_network, args.timeout))
            write_json(output / "evidence.json", record)
        record["allAssertionsPassed"] = True
    finally:
        write_json(output / "evidence.json", record)
    print(json.dumps({"evidence": str(output / "evidence.json"), "controlledFixtureAssertionsPassed": True,
                      "realPlatformAcceptance": False}))


def self_test():
    event = {"nativeFunction": "HttpFD.real_download.download", "observedBytes": FINAL_MAX + 1,
             "maxBytes": FINAL_MAX, "nativeSourceSha256": "a" * 64}
    with tempfile.TemporaryDirectory() as temporary:
        directory = pathlib.Path(temporary)
        task_root = directory / "task-root"
        (task_root / "work").mkdir(parents=True)
        (task_root / "work/appended.bin").write_bytes(b"abcx")
        verify_result("task", task_root, {"ok": False, "reason": "SOURCE_FETCH_UNAVAILABLE"}, {},
                      {"files": [{"path": "/task/work/appended.bin", "bytes": 3}]})
        snapshot = {"physical-worker-proof.json": json.dumps({"nativeSizeRejections": [event]})}
        verify_result("oversize", directory, {"ok": False, "reason": "MEDIA_TOO_LARGE"}, snapshot)
        for result, snapshot in (
                ({"ok": False, "reason": "MEDIA_DOWNLOAD_FAILED"},
                 {"physical-worker-proof.json": json.dumps({"nativeSizeRejections": [event]})}),
                ({"ok": False, "reason": "MEDIA_TOO_LARGE"},
                 {"physical-worker-proof.json": json.dumps({"nativeSizeRejections": []})}),
                ({"ok": False, "reason": "MEDIA_DOWNLOAD_FAILED"},
                 {"physical-worker-proof.json": json.dumps({"nativeSizeRejections": []})}),
                ({"ok": False, "reason": "SOURCE_TIMEOUT"},
                 {"physical-worker-proof.json": json.dumps({"nativeSizeRejections": [event]})})):
            try:
                verify_result("oversize", directory, result, snapshot)
            except AssertionError:
                pass
            else:
                raise AssertionError("unproven size rejection was accepted")
        (directory / "task/work").mkdir(parents=True)
        (directory / "task/work/unused.bin").write_bytes(b"")
        try:
            verify_result("task", directory, {"ok": False, "reason": "SOURCE_TIMEOUT"}, {},
                          {"files": [{"path": "/task/work/unused.bin", "bytes": 0}]})
        except AssertionError:
            pass
        else:
            raise AssertionError("task SOURCE_TIMEOUT was accepted as budget monitor success")
    print(json.dumps({"resultAssertionSelfTest": True, "formalPhysicalLoadExecuted": False}))


if __name__ == "__main__":
    self_test() if sys.argv[1:] == ["--self-test"] else main()
