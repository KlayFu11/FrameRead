import argparse
import hashlib
import json
import os
import statistics
import subprocess
import time
from pathlib import Path
from urllib.parse import urlencode

from resources import snapshot


ROOT = Path("/root/frameread-s12")
BASE = "http://127.0.0.1:19190"


def require(value, message):
    if not value:
        raise AssertionError(message)


def resource_summary(before, after):
    first = {(p["pid"], p["started"]): p for p in before["processes"]}
    last = {(p["pid"], p["started"]): p for p in after["processes"]}
    return {
        "snapshotCount": 2,
        "survivingProcesses": [{
            "pid": key[0], "started": key[1],
            "cpuDeltaSeconds": round(last[key]["cpuSeconds"] - first[key]["cpuSeconds"], 6),
            "rssBeforeBytes": first[key]["rssBytes"], "rssAfterBytes": last[key]["rssBytes"],
        } for key in sorted(first.keys() & last.keys())],
        "disappearedPids": sorted(key[0] for key in first.keys() - last.keys()),
        "newPids": sorted(key[0] for key in last.keys() - first.keys()),
    }


def main():
    parser = argparse.ArgumentParser(description="S12 real same-byte report reuse and repeated read resource baseline")
    parser.add_argument("session", type=Path, help="Existing owner's private credentials and GENERAL goal")
    parser.add_argument("video", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--source-media", type=int, required=True)
    parser.add_argument("--expected-sha256", required=True)
    parser.add_argument("--reads", type=int, default=20)
    args = parser.parse_args()
    if (os.environ.get("WSL_DISTRO_NAME") != "FrameRead-S12" or Path.cwd().resolve() != ROOT
            or os.environ.get("DOCKER_HOST") != "unix:///var/run/docker.sock"
            or os.environ.get("DOCKER_CONFIG") != str(ROOT / "runtime/s12/docker-config")
            or any(os.environ.get(key) for key in ("DOCKER_CONTEXT", "DOCKER_TLS_VERIFY", "DOCKER_CERT_PATH"))
            or args.output.resolve().parent != ROOT / "runtime/s12"
            or not args.video.is_file() or args.source_media <= 0 or args.reads < 20):
        parser.error("Use dedicated S12 checkout/socket/config, real input, positive source and at least 20 reads")
    os.umask(0o077)
    args.output.mkdir(mode=0o700, exist_ok=False)
    session = json.loads(args.session.read_bytes())
    require(session["mode"] == "GENERAL" and bool(session["goal"]), "Existing GENERAL scope required")
    with args.video.open("rb") as stream:
        sample_hash = hashlib.file_digest(stream, "sha256").hexdigest()
    require(sample_hash == args.expected_sha256, "Actual video bytes differ from expected sample")
    evidence = {
        "passed": False, "checks": [], "sourceMediaId": args.source_media,
        "sampleSha256": sample_hash, "sampleBytes": args.video.stat().st_size,
        "goalSha256": hashlib.sha256(session["goal"].encode()).hexdigest(), "mode": "GENERAL",
        "revision": subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(),
        "scriptSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "resourceHelperSha256": hashlib.sha256((Path(__file__).parent / "resources.py").read_bytes()).hexdigest(),
        "resources": {}, "reads": [],
        "boundary": "Dedicated S12 instance; actual login, ordinary same-byte upload, analysis submit and scoped reads; "
                    "read-only SQL. Two resource snapshots per phase are not peaks. CPU deltas include sampling and "
                    "assertion overhead and only surviving PID/start identities; short-lived children may be missed. "
                    "WSL memory is distro-wide; Docker stats are facility snapshots. One reuse run and sequential "
                    "reads do not establish an SLO, optimization gain or concurrent capacity.",
    }

    def save():
        (args.output / "reuse-evidence.json").write_text(json.dumps(evidence, indent=2), encoding="utf-8")

    def check(value, message):
        require(value, message)
        evidence["checks"].append(message)
        save()
        print("PASS " + message, flush=True)

    def request(label, path, token=None, method="GET", body=None, video=None, params=None):
        if params:
            path += "?" + urlencode(params)
        response = args.output / f"private-{label}-response.json"
        payload = args.output / f"private-{label}-body.json"
        command = ["curl", "--noproxy", "*", "--silent", "--show-error", "--max-time", "180",
                   "--request", method, "--output", str(response), "--write-out", "%{http_code}", BASE + path]
        config = None
        if token is not None:
            require(token and all(c.isascii() and (c.isalnum() or c in "-_.") for c in token), "Invalid bearer token")
            command += ["--config", "-"]
            config = ('header = "Authorization: Bearer ' + token + '"\n').encode()
        try:
            if body is not None:
                payload.write_text(json.dumps(body), encoding="utf-8")
                command += ["--header", "Content-Type: application/json", "--data-binary", "@" + str(payload)]
            if video is not None:
                command += ["--form", "file=@" + str(video.resolve())]
            result = subprocess.run(command, input=config, capture_output=True, timeout=185)
            require(result.returncode == 0 and result.stdout in (b"200", b"202"), label + ": HTTP request failed")
            envelope = json.loads(response.read_bytes())
            require(envelope.get("code") == 0, label + ": business response failed")
            return envelope["data"]
        finally:
            # 交付证据仅保留哈希、ID、计数与计时，不保留令牌、完整报告或请求正文。
            response.unlink(missing_ok=True)
            payload.unlink(missing_ok=True)

    def sql(statement):
        result = subprocess.run([
            "docker", "--host", "unix:///var/run/docker.sock", "compose", "--project-name", "frameread-s12",
            "--env-file", ".env", "exec", "-T", "mysql", "sh", "-c",
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --default-character-set=utf8mb4 -N -B --raw media_db -e "$1"',
            "sh", statement,
        ], capture_output=True, timeout=30)
        require(result.returncode == 0, "Dedicated read-only database query failed")
        return result.stdout.decode("utf-8").strip()

    def calls(media):
        return int(sql(f"SELECT COUNT(*) FROM analysis_model_calls WHERE media_id={int(media)}"))

    def same_owned_bytes(media, owner):
        row = sql(f"SELECT user_id,source_sha256 FROM media_files WHERE id={int(media)} AND deleted=0").split("\t")
        return len(row) == 2 and row[0] == str(owner) and row[1] == sample_hash

    def work(media):
        key = "work:v2:GENERAL:" + evidence["goalSha256"]
        return json.loads(sql(f"SELECT payload FROM agent_checkpoints WHERE media_id={int(media)} AND checkpoint_key='{key}'"))

    def status(label, media, token):
        return request(label, "/analysis/analysis-status", token, params={
            "id": media, "goal": session["goal"], "mode": "GENERAL"})

    def report_hash(current):
        require(current.get("state") == "COMPLETED" and current.get("completionId")
                and isinstance(current.get("result"), str) and current["result"].strip(), "Durable completed report required")
        return hashlib.sha256(current["result"].encode()).hexdigest()

    def sample(phase, edge):
        result = snapshot(ROOT)
        evidence["resources"].setdefault(phase, {})[edge] = result
        save()
        require(result["dockerExit"] == 0 and result["containers"] and result["processes"],
                "Real application and facility resource samples required")
        if edge == "after":
            evidence["resources"][phase]["summary"] = resource_summary(evidence["resources"][phase]["before"], result)
            save()

    try:
        check(request("health", "/health") == "UP", "Dedicated API is healthy")
        login = request("login", "/user/login", method="POST", body={key: session[key] for key in ("username", "password")})
        token = login["token"]
        check(bool(token and login["userInfo"]["id"]), "Existing sample owner logged in")
        owner = int(login["userInfo"]["id"])
        check(same_owned_bytes(args.source_media, owner), "Source belongs to the logged-in owner and matches the actual video SHA256")
        source = status("source", args.source_media, token)
        source_hash = report_hash(source)
        source_work = work(args.source_media)
        source_calls = calls(args.source_media)
        check(source_calls > 0 and source_work["completionId"] == source["completionId"],
              "Existing source owns a completed scope with actual model ledger entries")
        evidence.update(sourceCompletionId=source["completionId"], sourceReportSha256=source_hash,
                        sourceLedgerCallsBefore=source_calls)
        sample("upload", "before")
        started = time.monotonic()
        target = int(request("upload", "/media/upload", token, method="POST", video=args.video)["id"])
        evidence["uploadSeconds"] = round(time.monotonic() - started, 6)
        evidence["targetMediaId"] = target
        sample("upload", "after")
        check(target > 0 and target != args.source_media and calls(target) == 0
              and same_owned_bytes(target, owner), "Ordinary upload created separate same-owner same-byte media with zero model calls")
        sample("reuse", "before")
        started = time.monotonic()
        request("submit", "/analysis/ai", token, method="POST", params={"id": target, "goal": session["goal"], "mode": "GENERAL"})
        evidence["submitResponseSeconds"] = round(time.monotonic() - started, 6)
        stages = []
        deadline = started + 900
        while time.monotonic() < deadline:
            current = status("target-status", target, token)
            stage = [current.get("state"), current.get("stage")]
            if not stages or stages[-1]["stateStage"] != stage:
                stages.append({"stateStage": stage, "elapsedSeconds": round(time.monotonic() - started, 6)})
            if current.get("state") in ("COMPLETED", "FAILED"):
                break
            time.sleep(1)
        else:
            raise AssertionError("Reuse did not reach terminal state before deadline")
        evidence.update(submitToTerminalSeconds=round(time.monotonic() - started, 6), observedStages=stages)
        sample("reuse", "after")
        target_hash = report_hash(current)
        target_work = work(target)
        evidence.update(targetCompletionId=current["completionId"], targetReportSha256=target_hash,
                        route=target_work.get("route"), targetLedgerCallsAfterReuse=calls(target))
        check(target_work.get("route") == "REPORT_REUSE" and evidence["targetLedgerCallsAfterReuse"] == 0,
              "Real work route is REPORT_REUSE with zero target model calls")
        check(current["completionId"] != source["completionId"] and target_work["completionId"] == current["completionId"]
              and target_hash == source_hash, "Target owns an independent completion containing the unchanged report")
        check(calls(args.source_media) == source_calls, "Reuse added no source model calls")
        sample("reads", "before")
        for index in range(args.reads):
            started = time.monotonic()
            reopened = status(f"reopen-{index + 1:02}", target, token)
            elapsed = round(time.monotonic() - started, 6)
            digest = report_hash(reopened)
            count = calls(target)
            require(reopened["completionId"] == current["completionId"] and digest == target_hash and count == 0,
                    "Repeated scoped read changed completion/report or added target model calls")
            evidence["reads"].append({"index": index + 1, "seconds": elapsed, "completionId": reopened["completionId"],
                                      "reportSha256": digest, "ledgerCalls": count})
            save()
        sample("reads", "after")
        durations = [entry["seconds"] for entry in evidence["reads"]]
        evidence["readSummary"] = {"count": len(durations), "minSeconds": min(durations),
                                   "medianSeconds": statistics.median(durations), "maxSeconds": max(durations)}
        evidence.update(sourceLedgerCallsAfter=calls(args.source_media), targetLedgerCallsAfterReads=calls(target))
        check(evidence["sourceLedgerCallsAfter"] == source_calls and evidence["targetLedgerCallsAfterReads"] == 0,
              "All repeated reads preserve completion/report and add zero source or target model calls")
        evidence["passed"] = True
    except (AssertionError, KeyError, ValueError, OSError, subprocess.SubprocessError) as error:
        # 异常仅记录类型，避免外部响应或进程错误携带凭据。
        evidence["failureType"] = type(error).__name__
    finally:
        save()
    print(json.dumps({key: evidence.get(key) for key in (
        "passed", "sourceMediaId", "targetMediaId", "submitToTerminalSeconds", "readSummary", "failureType")}))
    return 0 if evidence["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
