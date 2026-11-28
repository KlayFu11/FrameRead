import argparse
import hashlib
import json
import os
import subprocess
import time
from pathlib import Path
from urllib.parse import urlencode


REQUIRED = {
    "GENERAL": set(),
    "LEARNING": {"outline", "keypoints", "quiz", "pitfalls"},
    "REVIEW": {"fallacies", "exaggerations", "omissions", "doubtful"},
    "CREATION": {"highlights", "titles", "intro", "script"},
}


def main():
    parser = argparse.ArgumentParser(description="Real four-mode and AUTO acceptance using an existing S12 sample")
    parser.add_argument("session", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--reuse-completed", action="store_true", help="Verify prior completed mode scopes without new analyses")
    parser.add_argument("--continue-completed", action="store_true", help="Read completed scopes and run only missing scopes")
    parser.add_argument("--concise-goals", action="store_true", help="Request concise REVIEW and CREATION results while retaining all required sections")
    args = parser.parse_args()
    if os.environ.get("WSL_DISTRO_NAME") != "FrameRead-S12" or Path.cwd().resolve() != Path("/root/frameread-s12"):
        parser.error("Run in the dedicated Linux checkout")
    os.umask(0o077)
    args.output.mkdir(parents=True, exist_ok=False)
    session = json.loads(args.session.read_text(encoding="utf-8"))
    media = int(session["mediaId"])
    evidence = {"passed": False, "mediaId": media, "boundary": "real configured models and existing fixed sample; no fixture responses",
                "revision": subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(), "scopes": []}
    token = None

    def request(label, path, method="GET", body=None, expected=(200,)):
        response = args.output / (label + ".json")
        payload = args.output / (label + "-private-request.json")
        command = ["curl", "--noproxy", "*", "--silent", "--show-error", "--max-time", "180", "--request", method,
                   "--output", str(response), "--write-out", "%{http_code}", "http://127.0.0.1:19190" + path]
        credentials = None
        if token:
            command += ["--config", "-"]
            credentials = ('header = "Authorization: Bearer ' + token + '"\n').encode()
        if body is not None:
            payload.write_text(json.dumps(body, ensure_ascii=False), encoding="utf-8")
            command += ["--header", "Content-Type: application/json", "--data-binary", "@" + str(payload)]
        try:
            result = subprocess.run(command, input=credentials, capture_output=True, timeout=190)
            if result.returncode or int(result.stdout) not in expected:
                raise AssertionError(label + ": HTTP request failed; inspect private evidence")
            envelope = json.loads(response.read_bytes())
            if envelope.get("code") != 0:
                raise AssertionError(label + ": business request failed")
            return envelope["data"]
        finally:
            payload.unlink(missing_ok=True)
            if label == "login":
                response.unlink(missing_ok=True)

    def sql(statement):
        result = subprocess.run(["docker", "--host", "unix:///var/run/docker.sock", "compose", "--project-name", "frameread-s12",
                                 "--env-file", ".env", "exec", "-T", "mysql", "sh", "-c",
                                 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --default-character-set=utf8mb4 -N -B --raw media_db -e "$1"',
                                 "sh", statement], capture_output=True, timeout=30)
        if result.returncode:
            raise AssertionError("Dedicated database read failed")
        return result.stdout.decode("utf-8").strip()

    def calls():
        return int(sql(f"SELECT COUNT(*) FROM analysis_model_calls WHERE media_id={media}"))

    def status(label, scope):
        return request(label, "/analysis/analysis-status?" + urlencode({"id": media, "goal": scope["goal"], "mode": scope["mode"]}))

    def save():
        (args.output / "modes-evidence.json").write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding="utf-8")

    try:
        token = request("login", "/user/login", "POST", {key: session[key] for key in ("username", "password")})["token"]
        for mode in REQUIRED:
            scope = {"mode": mode, "goal": "S12 modes acceptance: explain this AI memory tutorial with timed evidence", "passed": False}
            evidence["scopes"].append(scope)
            if mode == "GENERAL":
                scope["goal"] = session["goal"]
            elif args.concise_goals and mode in ("REVIEW", "CREATION"):
                scope["goal"] += "; use at most 300 words, preserve every required mode section and state evidence limits"
            submit = mode != "GENERAL" and not args.reuse_completed
            if submit and args.continue_completed:
                submit = status(mode + "-initial", scope)["state"] != "COMPLETED"
            if submit:
                before = calls()
                started = time.monotonic()
                request(mode + "-submit", "/analysis/ai?" + urlencode({"id": media, "goal": scope["goal"], "mode": mode}), "POST", expected=(200, 202))
                for attempt in range(300):
                    current = status(f"{mode}-status-{attempt:03}", scope)
                    scope["observedState"] = current["state"]
                    scope["elapsedSeconds"] = round(time.monotonic() - started, 3)
                    save()
                    if current["state"] == "COMPLETED":
                        break
                    if current["state"] == "FAILED":
                        raise AssertionError(mode + ": " + str(current.get("reason")))
                    time.sleep(3)
                else:
                    raise AssertionError(mode + ": terminal deadline expired")
                scope["newModelCalls"] = calls() - before
                if scope["newModelCalls"] <= 0:
                    raise AssertionError(mode + ": expected actual model execution")
            current = status(mode + "-completed", scope)
            assert current["state"] == "COMPLETED" and current["completionId"] and current["result"]
            digest = hashlib.sha256(scope["goal"].encode()).hexdigest()
            key = f"goal:v2:{mode}:{digest}:result"
            state = json.loads(sql(f"SELECT payload FROM agent_checkpoints WHERE media_id={media} AND checkpoint_key='{key}'"))
            assert state["goal"] == scope["goal"] and state["plan"]["tasks"] and state["result"]["evidence"]
            if mode != "GENERAL":
                work_key = f"work:v2:{mode}:{digest}"
                work = json.loads(sql(f"SELECT payload FROM agent_checkpoints WHERE media_id={media} AND checkpoint_key='{work_key}'"))
                admission = work["admissionId"]
                assert len(admission) == 36 and all(char in "0123456789abcdef-" for char in admission)
                scope["persistedAdmissionModelCalls"] = int(sql(f"SELECT COUNT(*) FROM analysis_model_calls WHERE media_id={media} AND admission_id='{admission}'"))
                assert work["route"] == "LOCAL" and scope["persistedAdmissionModelCalls"] > 0
            sections = {section["key"] for section in state["result"].get("sections", []) if section["items"]}
            assert REQUIRED[mode] <= sections, mode + ": missing mode sections"
            scope.update(completionId=current["completionId"], sectionKeys=sorted(sections), round=state["round"],
                         criticPassed=state["critique"]["passed"], reportSha256=hashlib.sha256(current["result"].encode()).hexdigest())
            before = calls()
            reopened = status(mode + "-reopened", scope)
            assert reopened == current and calls() == before
            scope["passed"] = True
            save()
            print("PASS real mode " + mode, flush=True)
        auto_goal = session["goal"]
        auto = request("auto-route", "/analysis/route", "POST", {"goal": auto_goal})
        assert auto["mode"] in REQUIRED and auto["reason"]
        matching = next(scope for scope in evidence["scopes"] if scope["mode"] == auto["mode"])
        assert matching["goal"] == auto_goal, 'AUTO must submit the exact goal that was routed'
        # AUTO 在客户端落定具体模式后再提交；同作用域普通重发应回读原完成。
        before = calls()
        request("auto-submit", "/analysis/ai?" + urlencode({"id": media, "goal": matching["goal"], "mode": auto["mode"]}), "POST", expected=(200, 202))
        reread = status("auto-completed", matching)
        assert reread["completionId"] == matching["completionId"] and calls() == before
        evidence.update(auto={**auto, "sameScopeCompletedRead": True}, passed=True)
    finally:
        save()


if __name__ == "__main__":
    main()
