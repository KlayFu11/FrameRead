import argparse
import hashlib
import json
import os
import secrets
import subprocess
import time
from pathlib import Path
from urllib.parse import urlencode


BASE = "http://127.0.0.1:19190"


def main():
    parser = argparse.ArgumentParser(description="S12 real API acceptance on the dedicated instance")
    parser.add_argument("video", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    if os.environ.get("WSL_DISTRO_NAME") != "FrameRead-S12":
        parser.error("Run inside FrameRead-S12 with its local Docker Engine")
    if not args.video.is_file():
        parser.error("A real, readable video sample is required")
    os.umask(0o077)
    args.output.mkdir(parents=True, exist_ok=False)
    checks = []
    with args.video.open("rb") as sample:
        sample_hash = hashlib.file_digest(sample, "sha256").hexdigest()
    evidence = {"boundary": "real HTTP, configured models and dedicated middleware", "checks": checks,
                "passed": False, "sampleSha256": sample_hash, "timings": {}}

    def save():
        (args.output / "api-evidence.json").write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding="utf-8")

    def check(condition, description):
        if not condition:
            raise AssertionError(description)
        checks.append(description)
        save()
        print("PASS " + description, flush=True)

    def query(path, **params):
        return path + "?" + urlencode(params)

    def request(label, path, token=None, method="GET", body=None, video=None, expected=(200,), private=False):
        output = args.output / (label + ".json")
        command = ["curl", "--noproxy", "*", "--silent", "--show-error", "--max-time", "180",
                   "--request", method, "--output", str(output), "--write-out", "%{http_code}", BASE + path]
        config = None
        source = None
        if token:
            command += ["--config", "-"]
            config = ('header = "Authorization: Bearer ' + token + '"\n').encode()
        if body is not None:
            source = args.output / (label + "-request.json")
            source.write_text(json.dumps(body, ensure_ascii=False), encoding="utf-8")
            command += ["--header", "Content-Type: application/json", "--data-binary", "@" + str(source)]
        if video:
            command += ["--form", "file=@" + str(video.resolve())]
        try:
            response = subprocess.run(command, input=config, capture_output=True, timeout=185)
            if response.returncode:
                raise AssertionError(f"{label}: curl exit {response.returncode}; inspect the private response file")
            status = int(response.stdout)
            if status not in expected:
                raise AssertionError(f"{label}: HTTP {status}, expected {expected}; inspect the private response file")
            envelope = json.loads(output.read_bytes())
            if status < 300 and envelope.get("code") != 0:
                raise AssertionError(f"{label}: unexpected business code {envelope.get('code')}")
            if status >= 400:
                check(envelope.get("code") not in (None, 0), label + " returns a business error")
            return envelope.get("data", envelope)
        finally:
            if private:
                output.unlink(missing_ok=True)
            if source:
                source.unlink(missing_ok=True)

    def sql(statement):
        command = ["docker", "--host", "unix:///var/run/docker.sock", "compose", "--project-name", "frameread-s12",
                   "--env-file", ".env", "exec", "-T", "mysql", "sh", "-c",
                   'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --default-character-set=utf8mb4 -N -B --raw media_db -e "$1"',
                   "sh", statement]
        result = subprocess.run(command, capture_output=True, timeout=30)
        if result.returncode:
            raise AssertionError("Dedicated MySQL assertion failed")
        return result.stdout.decode("utf-8").strip()

    def account(label):
        credentials = {"username": "s12" + label + secrets.token_hex(4), "password": "S12" + secrets.token_hex(12)}
        # 失败时仍能使用本次专用账号检查现场，不依赖截取会话缓存或重置用户密码。
        (args.output / ("private-" + label + ".json")).write_text(json.dumps(credentials), encoding="utf-8")
        request(label + "-register", "/user/register", method="POST", body=credentials, private=True)
        login = request(label + "-login", "/user/login", method="POST", body=credentials, private=True)
        check(bool(login["token"] and login["userInfo"]["id"]), label + " registers and logs in")
        return credentials, login["token"], login["userInfo"]["id"]

    goal = "S12 acceptance: explain the video with timed evidence"

    def status(label, token, media):
        return request(label, query("/analysis/analysis-status", id=media, goal=goal, mode="GENERAL"), token)

    def analyze(label, token, media):
        started = time.monotonic()
        timing = {"mediaId": media, "observedStages": []}
        evidence["timings"][label] = timing
        request(label + "-submit", query("/analysis/ai", id=media, goal=goal, mode="GENERAL"), token,
                method="POST", expected=(200, 202))
        deadline = time.monotonic() + 900
        attempt = 0
        while time.monotonic() < deadline:
            attempt += 1
            current = status(f"{label}-status-{attempt:03}", token, media)
            stage = [current.get("state"), current.get("stage")]
            if not timing["observedStages"] or timing["observedStages"][-1]["stage"] != stage:
                timing["observedStages"].append({"stage": stage, "elapsedSeconds": round(time.monotonic() - started, 3)})
            timing["elapsedSeconds"] = round(time.monotonic() - started, 3)
            save()
            if current["state"] == "COMPLETED":
                check(bool(current.get("result") and current.get("completionId")), label + " has a durable completed report")
                return current
            if current["state"] == "FAILED":
                raise AssertionError(f"{label}: FAILED at {current.get('stage')} ({current.get('reason')})")
            time.sleep(3)
        raise AssertionError(label + ": analysis deadline expired")

    def work(media):
        key = "work:v2:GENERAL:" + hashlib.sha256(goal.encode()).hexdigest()
        return json.loads(sql(f"SELECT payload FROM agent_checkpoints WHERE media_id={int(media)} AND checkpoint_key='{key}'"))

    def count(media, admission=None):
        clause = ""
        if admission:
            if len(admission) != 36 or any(c not in "0123456789abcdef-" for c in admission):
                raise AssertionError("Invalid admission identity in checkpoint")
            clause = f" AND admission_id='{admission}'"
        return int(sql(f"SELECT COUNT(*) FROM analysis_model_calls WHERE media_id={int(media)}{clause}"))

    try:
        evidence["revision"] = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
        evidence["diff"] = subprocess.check_output(["git", "status", "--short"], text=True).splitlines()
        check(request("health", "/health") == "UP", "dedicated API health is UP")
        request("anonymous-list", "/media/list", expected=(401,))
        owner, token, owner_id = account("owner")
        other, foreign_token, _ = account("other")
        source = int(request("source-upload", "/media/upload", token, method="POST", video=args.video)["id"])
        original = analyze("source", token, source)
        source_work = work(source)
        check(source_work["route"] == "LOCAL" and count(source, source_work["admissionId"]) > 0,
              "fresh local source records model calls")
        target = int(request("target-upload", "/media/upload", token, method="POST", video=args.video)["id"])
        reused = analyze("target", token, target)
        target_work = work(target)
        check(target_work["route"] == "REPORT_REUSE" and count(target, target_work["admissionId"]) == 0,
              "same-user report reuse makes zero model calls")
        check(original["result"] == reused["result"] and original["completionId"] != reused["completionId"],
              "reused target owns an independent completion")
        for path in ["/media/source", "/media/playback", "/analysis/analysis-scopes"]:
            request("foreign-denied-" + path.rsplit("/", 1)[-1], query(path, id=target), foreign_token, expected=(403, 404))
        request("ordinary-admin-denied", "/admin/failed-analysis", token, expected=(403,))
        foreign = int(request("foreign-upload", "/media/upload", foreign_token, method="POST", video=args.video)["id"])
        analyze("foreign", foreign_token, foreign)
        foreign_work = work(foreign)
        check(foreign_work["route"] == "LOCAL" and count(foreign, foreign_work["admissionId"]) > 0,
              "cross-user identical media runs locally")
        calls_before = count(target)
        reopened = status("target-reopened", token, target)
        check(reopened["completionId"] == reused["completionId"] and reopened["result"] == reused["result"]
              and count(target) == calls_before, "reopen reads the same completion with zero new model calls")
        request("source-delete", query("/media/delete", id=source), token, method="DELETE")
        request("source-deleted", query("/media/source", id=source), token, expected=(404,))
        after_delete = status("target-after-source-delete", token, target)
        check(after_delete["completionId"] == reused["completionId"] and after_delete["result"] == reused["result"],
              "deleting the reuse source preserves the target report")
        request("target-evidence", query("/analysis/evidence-search", id=target, query="video evidence", details="true"), token)
        request("target-source", query("/media/source", id=target), token)
        playback = request("target-playback", query("/media/playback", id=target), token)
        check(isinstance(playback, str) and playback.startswith("http://127.0.0.1:19000/"),
              "playback uses the dedicated MinIO endpoint without URL rewriting")
        # 留给真实浏览器操作；会话只存本运行的私有文件，不写入可提交证据。
        session = {**owner, "otherUsername": other["username"], "otherPassword": other["password"],
                   "ownerId": owner_id, "mediaId": target, "foreignMediaId": foreign,
                   "filename": args.video.name, "goal": goal, "mode": "GENERAL", "completionId": reused["completionId"]}
        (args.output / "private-browser-session.json").write_text(json.dumps(session, ensure_ascii=False), encoding="utf-8")
        evidence.update(passed=True, mediaId=target, foreignMediaId=foreign, completionId=reused["completionId"])
    finally:
        save()


if __name__ == "__main__":
    main()
