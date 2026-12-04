import argparse
import hashlib
import json
import os
import subprocess
import time
from pathlib import Path
from urllib.parse import urlencode


ROOT = Path("/root/frameread-s12")


def main():
    parser = argparse.ArgumentParser(description="Read an existing scoped completion and prove zero new model ledger entries")
    parser.add_argument("session", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--baseline", type=Path)
    args = parser.parse_args()
    if (os.environ.get("WSL_DISTRO_NAME") != "FrameRead-S12" or Path.cwd().resolve() != ROOT
            or os.environ.get("DOCKER_HOST") != "unix:///var/run/docker.sock"
            or os.environ.get("DOCKER_CONFIG") != str(ROOT / "runtime/s12/docker-config")
            or any(os.environ.get(key) for key in ("DOCKER_CONTEXT", "DOCKER_TLS_VERIFY", "DOCKER_CERT_PATH"))
            or args.output.resolve().parent != ROOT / "runtime/s12"):
        parser.error("Use the dedicated S12 checkout and Docker socket/config with a new runtime/s12 child")
    os.umask(0o077)
    args.output.mkdir(mode=0o700)
    session = json.loads(args.session.read_bytes())
    media = int(session["mediaId"])
    if media <= 0:
        parser.error("Positive media ID required")

    def request(label, path, token=None, body=None):
        output = args.output / f"{label}.json"
        command = ["curl", "--noproxy", "*", "--silent", "--show-error", "--max-time", "90",
                   "--output", str(output), "--write-out", "%{http_code}", "http://127.0.0.1:19190" + path]
        payload = None
        if token is not None:
            if not token or any(not char.isascii() or not (char.isalnum() or char in "-_.") for char in token):
                raise AssertionError("Invalid bearer token")
            command += ["--config", "-"]
            payload = ('header = "Authorization: Bearer ' + token + '"\n').encode()
        if body is not None:
            command += ["--header", "Content-Type: application/json", "--data-binary", "@-"]
            payload = json.dumps(body).encode()
        try:
            response = subprocess.run(command, input=payload, capture_output=True, timeout=95)
            envelope = json.loads(output.read_bytes())
            if response.returncode != 0 or response.stdout != b"200" or envelope.get("code") != 0:
                raise AssertionError(f"{label} did not return successful HTTP business response")
            return envelope["data"]
        finally:
            if body is not None:
                output.unlink(missing_ok=True)

    def calls():
        query = f"SELECT COUNT(*) FROM analysis_model_calls WHERE media_id={media} AND deleted=0"
        command = ["docker", "--host", "unix:///var/run/docker.sock", "compose", "--project-name", "frameread-s12",
                   "--env-file", ".env", "exec", "-T", "mysql", "sh", "-c",
                   'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -N -B media_db -e "$1"', "sh", query]
        result = subprocess.run(command, capture_output=True, timeout=30)
        if result.returncode != 0:
            raise AssertionError("Dedicated model ledger query failed")
        return int(result.stdout)

    evidence = {"passed": False, "mediaId": media, "boundary": "real login and read-only scoped status; no analysis submission"}
    try:
        token = request("login", "/user/login", body={key: session[key] for key in ("username", "password")})["token"]
        before = calls()
        scope = urlencode({"id": media, "goal": session["goal"], "mode": session["mode"]})
        started = time.monotonic()
        current = request("status", "/analysis/analysis-status?" + scope, token=token)
        evidence["readSeconds"] = round(time.monotonic() - started, 6)
        after = calls()
        if current.get("state") != "COMPLETED" or current.get("completionId") != session["completionId"] or not current.get("result"):
            raise AssertionError("Original scoped completion was not preserved")
        evidence.update(completionId=current["completionId"], reportSha256=hashlib.sha256(current["result"].encode()).hexdigest(),
                        ledgerCallsBefore=before, ledgerCallsAfter=after)
        if before != after:
            raise AssertionError("Reading added a model ledger entry")
        if args.baseline:
            baseline = json.loads(args.baseline.read_bytes())
            if baseline.get("passed") is not True or any(baseline.get(key) != evidence[key]
                    for key in ("mediaId", "completionId", "reportSha256", "ledgerCallsBefore", "ledgerCallsAfter")):
                raise AssertionError("Completion, report or model ledger changed across restart")
        evidence["passed"] = True
    except (AssertionError, KeyError, ValueError, OSError, subprocess.SubprocessError) as error:
        evidence["failureType"] = type(error).__name__
    finally:
        (args.output / "reopen-evidence.json").write_text(json.dumps(evidence, indent=2), encoding="utf-8")
    print(json.dumps(evidence))
    return 0 if evidence["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
