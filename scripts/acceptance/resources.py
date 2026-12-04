import argparse
import json
import os
import signal
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path


def process_stat(pid):
    try:
        raw = Path(f"/proc/{pid}/stat").read_text()
        return raw[raw.rfind(") ") + 2:].split()
    except (FileNotFoundError, ProcessLookupError):
        return None


def application_groups(root):
    groups = set()
    for name in ("backend", "web"):
        record = root / "runtime/s12" / (name + ".pid")
        if not record.exists():
            continue
        pid, started = record.read_text().split()
        fields = process_stat(pid)
        if fields and fields[0] not in ("Z", "X") and fields[19] == started and fields[2] == pid:
            if Path(f"/proc/{pid}/cwd").resolve() == root:
                groups.add(pid)
    return groups


def snapshot(root):
    groups = application_groups(root)
    processes = []
    for entry in Path("/proc").iterdir():
        if not entry.name.isdigit():
            continue
        fields = process_stat(entry.name)
        if fields and fields[2] in groups and fields[0] not in ("Z", "X"):
            processes.append({"pid": int(entry.name), "group": int(fields[2]), "started": fields[19],
                              "cpuSeconds": (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK"),
                              "rssBytes": int(fields[21]) * os.sysconf("SC_PAGE_SIZE")})
    memory = {}
    for line in Path("/proc/meminfo").read_text().splitlines():
        key, value = line.split(":", 1)
        if key in {"MemTotal", "MemAvailable", "SwapTotal", "SwapFree", "Dirty", "Cached"}:
            memory[key + "Bytes"] = int(value.split()[0]) * 1024
    result = subprocess.run(["docker", "--host", "unix:///var/run/docker.sock", "stats", "--no-stream",
                             "--format", "{{json .}}"], capture_output=True, text=True, timeout=15)
    containers = [json.loads(line) for line in result.stdout.splitlines()] if result.returncode == 0 else None
    return {"at": datetime.now(timezone.utc).isoformat(), "processes": processes, "memory": memory,
            "containers": containers, "dockerExit": result.returncode}


def main():
    parser = argparse.ArgumentParser(description="Sample S12 process groups and its dedicated Engine during real acceptance")
    parser.add_argument("output", type=Path)
    parser.add_argument("--seconds", type=int, default=1200)
    parser.add_argument("--interval", type=float, default=5)
    args = parser.parse_args()
    if os.environ.get("WSL_DISTRO_NAME") != "FrameRead-S12" or args.seconds <= 0 or args.interval <= 0:
        parser.error("Run inside FrameRead-S12 with positive duration and interval")
    root = Path(__file__).resolve().parents[2]
    if str(root).startswith("/mnt/"):
        parser.error("Use the dedicated Linux checkout")
    os.umask(0o077)
    args.output.mkdir(parents=True, exist_ok=False)
    stopped = False

    def stop(_signal, _frame):
        nonlocal stopped
        stopped = True

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    metadata = {"revision": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip(),
                "intervalSeconds": args.interval, "limitSeconds": args.seconds,
                "boundary": "sampled RSS and each live process cumulative CPU; exited or short-lived children may be missed; not total group CPU; Docker CLI samples may miss brief peaks"}
    (args.output / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
    deadline = time.monotonic() + args.seconds
    with (args.output / "samples.jsonl").open("x", encoding="utf-8") as output:
        while not stopped and time.monotonic() < deadline:
            started = time.monotonic()
            output.write(json.dumps(snapshot(root)) + "\n")
            output.flush()
            remaining = min(args.interval - (time.monotonic() - started), deadline - time.monotonic())
            if remaining > 0 and not stopped:
                time.sleep(remaining)


if __name__ == "__main__":
    main()
