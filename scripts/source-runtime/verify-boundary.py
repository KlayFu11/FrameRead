import argparse
import json
import pathlib
import subprocess
import tempfile
import time
import uuid


ROOT = pathlib.Path(__file__).resolve().parent
CAPABILITIES = ("NET_ADMIN", "SYS_ADMIN", "SETUID", "SETGID", "CHOWN", "DAC_OVERRIDE", "KILL", "SYS_PTRACE")


def docker(*arguments, check=True, timeout=40):
    return subprocess.run(["docker", *arguments], check=check, capture_output=True, text=True, timeout=timeout)


def run_container(image, directory, mounts, entrypoint=None):
    name = "frameread-boundary-" + uuid.uuid4().hex
    command = ["create", "--name", name, "--read-only", "--cap-drop", "ALL"]
    for capability in CAPABILITIES:
        command += ["--cap-add", capability]
    command += ["--security-opt", "seccomp=unconfined", "--pids-limit", "64", "--memory", "6g", "--cpus", "2"]
    for mount in ("/run:rw,nosuid,nodev,size=16m", "/tmp:rw,nosuid,nodev,size=16m", "/etc/netns:rw,nosuid,nodev,size=1m", "/work:rw,nosuid,nodev,size=4278190080"):
        command += ["--tmpfs", mount]
    command += ["--mount", f"type=bind,source={directory},target=/task"]
    for source, target in mounts:
        command += ["--mount", f"type=bind,source={source},target={target},readonly"]
    if entrypoint:
        command += ["--entrypoint", "python"]
    command += [image]
    if entrypoint:
        command += [entrypoint]
    try:
        docker(*command)
        started = time.monotonic()
        completed = docker("start", "--attach", name, check=False)
        inspection = json.loads(docker("inspect", name).stdout)[0]
        state = inspection["State"]
        proof = {"imageId": inspection["Image"], "elapsedSeconds": round(time.monotonic() - started, 2), "running": state["Running"], "exitCode": state["ExitCode"]}
        (directory / "container-evidence.json").write_text(json.dumps(proof, indent=2), encoding="utf-8")
        (directory / "container-output.txt").write_text(completed.stdout + completed.stderr, encoding="utf-8")
        assert not state["Running"]
        return proof
    finally:
        # create 的响应丢失也可能已创建容器，按本次唯一名称执行清理。
        removed = docker("rm", "--force", name, check=False)
        if removed.returncode:
            absent = docker("container", "ls", "--all", "--filter", f"name=^/{name}$", "--format", "{{.ID}}", check=False)
            if absent.returncode or absent.stdout.strip():
                raise RuntimeError(f"Could not confirm cleanup of verification container {name}")


def main():
    parser = argparse.ArgumentParser(description="Run controlled E1 boundary checks against the installed image runtime")
    parser.add_argument("--image", default="frameread-source:2026.10.26")
    parser.add_argument("--output", type=pathlib.Path)
    arguments = parser.parse_args()
    image_id = json.loads(docker("image", "inspect", arguments.image).stdout)[0]["Id"]
    directory = arguments.output.resolve() if arguments.output else pathlib.Path(tempfile.mkdtemp(prefix="frameread-boundary-"))
    directory.mkdir(parents=True, exist_ok=True)
    results = {"image": arguments.image, "imageId": image_id, "controlledFixtures": True, "runtimeSourceOverride": False, "cases": {}}
    boundary = directory / "boundary"
    boundary.mkdir()
    results["cases"]["boundary"] = run_container(image_id, boundary, [(ROOT / "test_source_boundary.py", "/proof.py")], "/proof.py")
    assert results["cases"]["boundary"]["exitCode"] == 0
    results["boundary"] = json.loads((boundary / "boundary-evidence.json").read_text(encoding="utf-8"))
    for case in ("deadline", "log", "task", "metadata"):
        task = directory / case
        task.mkdir(mode=0o777)
        # 故障夹具向任务目录写观测凭据，Linux 上也允许 UID65534 写入。
        task.chmod(0o777)
        request = {"mode": "inspect", "url": "https://fixture.invalid/video", "deadline": int((time.time() + (10 if case == "deadline" else 30)) * 1000), "finalMaxBytes": 2147483648, "taskMaxBytes": 4096 if case == "task" else 6442450944, "metadataMaxBytes": 1048576, "logMaxBytes": 1048576, "deniedNetworks": [], "dnsServers": ["8.8.8.8"], "fixture": case}
        (task / "source-request.json").write_text(json.dumps(request), encoding="utf-8")
        proof = run_container(image_id, task, [(ROOT / "fixtures/supervisor_worker.py", "/opt/source_worker.py")])
        result = json.loads((task / "source-result.json").read_text(encoding="utf-8"))
        observation = json.loads((task / "fixture-observed.json").read_text(encoding="utf-8"))
        assert observation["fixture"] == case
        assert proof["exitCode"] == 1 and result["ok"] is False
        assert result["reason"] == ("SOURCE_TIMEOUT" if case == "deadline" else "SOURCE_FETCH_UNAVAILABLE"), result
        assert result["boundary"] == "netns-nftables-v1"
        results["cases"][case] = {**proof, "result": result, "observation": observation}
    (directory / "evidence.json").write_text(json.dumps(results, indent=2), encoding="utf-8")
    print(json.dumps({"ok": True, "evidence": str(directory / "evidence.json"), "imageId": results["cases"]["boundary"]["imageId"]}))


if __name__ == "__main__":
    main()
