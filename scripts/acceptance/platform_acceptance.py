import argparse
import hashlib
import json
import os
import secrets
import subprocess
import time
from pathlib import Path
from urllib.parse import urlencode


ROOT = Path("/root/frameread-s12")
BASE = "http://127.0.0.1:19190"
SAMPLES = {
    "bilibili": ("https://www.bilibili.com/video/BV1Wy4y167Z9/?p=1", "BV1Wy4y167Z9", 1, "254959398"),
    "bilibili-alternate": ("https://www.bilibili.com/video/BV1J94y177Nt/?p=8", "BV1J94y177Nt", 8, "1359949382"),
    "bilibili-short": ("https://www.bilibili.com/video/BV1J94y177Nt/?p=65", "BV1J94y177Nt", 65, "1359963669"),
    "youtube": ("https://www.youtube.com/watch?v=jNQXAC9IVRw", "jNQXAC9IVRw", None, "jNQXAC9IVRw"),
}
GOAL = ("Write a concise summary in at most 300 words with three conclusions. "
        "Quote short concrete subtitle phrases, their times and the PLATFORM_SUBTITLE source. "
        "Use only the adopted video evidence; state any evidence limits briefly.")
QUESTION = "Quote the first spoken phrase explaining the topic and give its time."


def require(value, message):
    if not value:
        raise AssertionError(message)


def request(output, label, path, *, token=None, method="GET", params=None, body=None, timeout=180, private=False):
    if params:
        path += "?" + urlencode(params)
    response = output / f"{label}.json"
    payload = output / f"private-{label}-body.json"
    command = ["curl", "--noproxy", "*", "--silent", "--show-error", "--max-time", str(timeout),
               "--request", method, "--output", str(response), "--write-out", "%{http_code}", BASE + path]
    config = None
    if token is not None:
        require(token and all(c.isascii() and (c.isalnum() or c in "-_.") for c in token), "Invalid bearer token")
        command += ["--config", "-"]
        config = ("header = \"Authorization: Bearer " + token + "\"\n").encode()
    try:
        if body is not None:
            payload.write_text(json.dumps(body), encoding="utf-8")
            command += ["--header", "Content-Type: application/json", "--data-binary", "@" + str(payload)]
        result = subprocess.run(command, input=config, capture_output=True, timeout=timeout + 5)
        require(result.returncode == 0, f"{label}: curl exit {result.returncode}")
        status = int(result.stdout)
        envelope = json.loads(response.read_bytes())
        code = envelope.get("code") if type(envelope.get("code")) is int else None
        data = envelope.get("data")
        reason = data.get("reason") if isinstance(data, dict) else envelope.get("reason")
        stage = data.get("stage") if isinstance(data, dict) else None
        if not (isinstance(reason, str) and len(reason) <= 80 and reason.isascii()
                and reason.replace("_", "").isalnum()):
            reason = None
        if not (isinstance(stage, str) and len(stage) <= 40 and stage.isascii()
                and stage.replace("_", "").isalnum()):
            stage = None
        require(status in (200, 202) and code == 0, f"{label}: HTTP {status}, code {code}, reason {reason}, stage {stage}")
        return data
    finally:
        if private:
            response.unlink(missing_ok=True)
        if body is not None:
            payload.unlink(missing_ok=True)


def read_materials(output, helper, media, consumers=False):
    target = output / ("consumer-materials.jsonl" if consumers else "materials.jsonl")
    arguments = (["--consumers", str(media), str(output / "reopened.json"), str(output / "follow-up.json")]
                 if consumers else [str(media)])
    with target.open("wb") as stream:
        result = subprocess.run(
            ["java", "-Djava.net.preferIPv4Stack=true", "-cp",
             "server/target/classes:runtime/s12/BOOT-INF/lib/*", str(helper), *arguments],
            stdout=stream, stderr=subprocess.DEVNULL, timeout=150)
    require(result.returncode == 0, "Read-only material inspection failed; see materials.jsonl")
    return json.loads(target.read_bytes())


def work_route(media):
    key = "work:v2:GENERAL:" + hashlib.sha256(GOAL.encode()).hexdigest()
    query = f"SELECT payload FROM agent_checkpoints WHERE media_id={media} AND checkpoint_key='{key}'"
    command = ["docker", "--host", "unix:///var/run/docker.sock", "compose", "--project-name", "frameread-s12",
               "--env-file", ".env", "exec", "-T", "mysql", "sh", "-c",
               "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -uroot -N -B --raw media_db -e \"$1\"", "sh", query]
    result = subprocess.run(command, capture_output=True, timeout=30)
    require(result.returncode == 0, "Dedicated MySQL work route query failed")
    return json.loads(result.stdout)["route"]


def run(output, helper, sample):
    platform = sample.split("-", 1)[0]
    url, video_id, part, member = SAMPLES[sample]
    evidence = {"platform": platform, "publicUrl": url, "passed": False, "checks": [], "stages": [],
                "scriptSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                "materialHelperSha256": hashlib.sha256(helper.read_bytes()).hexdigest(),
                "revision": subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(),
                "diff": subprocess.check_output(["git", "status", "--short"], text=True).splitlines()}

    def save():
        (output / "platform-evidence.json").write_text(json.dumps(evidence, indent=2), encoding="utf-8")

    def check(value, message):
        require(value, message)
        evidence["checks"].append(message)
        save()
        print(f"PASS {platform}: {message}", flush=True)

    try:
        check(request(output, "health", "/health") == "UP", "dedicated API is healthy")
        credentials = {"username": "s12" + platform[:2] + secrets.token_hex(4),
                       "password": "S12" + secrets.token_hex(12)}
        (output / "private-owner.json").write_text(json.dumps(credentials), encoding="utf-8")
        request(output, "register", "/user/register", method="POST", body=credentials, private=True)
        login = request(output, "login", "/user/login", method="POST", body=credentials, private=True)
        token = login["token"]

        def authed(label, path, **kwargs):
            return request(output, label, path, token=token, **kwargs)

        check(bool(token and login["userInfo"]["id"]), "new account registered and logged in")
        check(authed("empty-list", "/media/list") == [], "new account has no media")
        started = time.monotonic()
        imported = authed("import", "/media/upload-url", method="POST", params={"url": url}, timeout=660)
        media = imported["id"]
        require(type(media) is int and media > 0, "Unexpected media ID")
        evidence.update(mediaId=media, importSeconds=round(time.monotonic() - started, 3))
        source = authed("source-before", "/media/source", params={"id": media})
        identity = (source["platform"], source["videoId"], source["part"], source["memberId"])
        check(identity == (platform.upper(), video_id, part, member) and source["durationSeconds"] > 0
              and source["adoptionState"] == "UNFIXED", "real import saved expected platform and member before analysis")
        playback = authed("playback", "/media/playback", params={"id": media}, private=True)
        check(isinstance(playback, str) and playback.startswith("http://127.0.0.1:19000/"),
              "real import exposes playback on dedicated MinIO")
        scope = {"id": media, "goal": GOAL, "mode": "GENERAL"}
        started = time.monotonic()
        authed("submit", "/analysis/ai", method="POST", params=scope)
        for attempt in range(1, 401):
            current = authed(f"status-{attempt:03}", "/analysis/analysis-status", params=scope)
            stage = [current.get("state"), current.get("stage"), current.get("reason")]
            elapsed = round(time.monotonic() - started, 3)
            if not evidence["stages"] or evidence["stages"][-1]["stateStageReason"] != stage:
                evidence["stages"].append({"stateStageReason": stage, "elapsedSeconds": elapsed})
                save()
            if current["state"] in ("FAILED", "COMPLETED") or elapsed >= 1200:
                break
            time.sleep(3)
        evidence["analysisSeconds"] = elapsed
        require(current["state"] == "COMPLETED", f"fresh report did not complete: {stage}")
        completion = current.get("completionId")
        evidence["completionId"] = completion
        check(isinstance(current.get("result"), str) and bool(current["result"].strip()) and bool(completion),
              "fresh analysis returned a durable report")
        (output / "private-browser-session.json").write_text(json.dumps({
            **credentials, "ownerId": login["userInfo"]["id"], "mediaId": media, "filename": imported["filename"],
            "goal": GOAL, "mode": "GENERAL", "completionId": completion,
        }), encoding="utf-8")
        source = authed("source-after", "/media/source", params={"id": media})
        check(source["adoptionState"] == "FIXED" and source["textSourceKind"] == "SUBTITLE"
              and source["timePrecision"] == "CUE", "source API reports fixed cue-level platform subtitles")
        trace = authed("analysis-trace", "/analysis/agent-trace", params=scope)
        counters = trace["counters"]
        route = work_route(media)
        evidence.update(analysisCounters=counters, workRoute=route)
        check(trace["taskId"] == media and route == "LOCAL" and counters.get("modelCalls", 0) > 0
              and all(counters.get(key, 0) == 0 for key in (
                  "reportReuseHits", "checkpointHits", "contextCheckpointHits", "wholeMaterialReuseHits", "textReuseHits")),
              "analysis performed fresh work without observed report or fixed material reuse")
        check(counters.get("asrCalls", 0) == 0 and counters.get("ocrCalls", 0) > 0,
              "analysis trace reports zero ASR requests and positive OCR calls")
        material = read_materials(output, helper, media)
        text = material["text"]
        check(material["mediaId"] == media and material["manifestAndPayloadVerified"]
              and material["adoptionMatchesPayload"] and text["kind"] == "SUBTITLE"
              and text["validObservationsCount"] > 0 and len(text["originalSha256"]) == 64,
              "fixed subtitle payload, original digest and adoption match the stored material")
        check(any(frame["objectStatus"] == "AVAILABLE" for frame in material["frames"]),
              "fixed material contains an available keyframe")
        evidence["validOcrFrames"] = sum(frame["ocrStatus"] == "VALID" and frame["ocrCharacters"] > 0
                                          for frame in material["frames"])
        started = time.monotonic()
        answer = authed("follow-up", "/analysis/follow-up", method="POST",
                         params={**scope, "completionId": completion, "question": QUESTION}, timeout=250)
        evidence["followUpSeconds"] = round(time.monotonic() - started, 3)
        follow_trace = authed("follow-up-trace", "/analysis/agent-trace", params={**scope, "goal": QUESTION})
        follow_counters = follow_trace["counters"]
        evidence["followUpCounters"] = follow_counters
        check(isinstance(answer, str) and bool(answer.strip()) and follow_trace["taskId"] == media
              and follow_trace["traceId"] != trace["traceId"] and follow_counters.get("modelCalls", 0) > 0
              and follow_counters.get("asrCalls", 0) == 0 and follow_counters.get("ocrCalls", 0) == 0,
              "scoped follow-up calls the model without rerunning ASR or OCR")
        reopened = authed("reopened", "/analysis/analysis-status", params=scope)
        check(reopened["completionId"] == completion and reopened["result"] == current["result"],
              "reopening reads the same completion and report")
        found = authed("evidence-search", "/analysis/evidence-search", params={
            "id": media, "query": QUESTION, "details": "true"})
        check(any(hit["source"] in ("PLATFORM_SUBTITLE", "PLATFORM_SUBTITLE+OCR")
                  and hit["transcript"].strip() and hit["startMs"] < hit["endMs"] for hit in found["hits"]),
              "search returns timed evidence with actual subtitle text")
        consumed = read_materials(output, helper, media, consumers=True)
        check(consumed.get("reportUsesTimedSubtitle") is True and consumed.get("followUpUsesTimedSubtitle") is True,
              "report and this follow-up each quote an adopted subtitle cue with its matching time and source")
        evidence["passed"] = True
    except AssertionError as error:
        evidence["failure"] = str(error)
        print(f"FAIL {platform}: {error}", flush=True)
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError) as error:
        evidence["failure"] = type(error).__name__
        print(f"FAIL {platform}: {type(error).__name__}; inspect private run artifacts", flush=True)
    finally:
        save()
    return evidence["passed"]


def main():
    parser = argparse.ArgumentParser(description="Run a real S12 platform subtitle acceptance case")
    parser.add_argument("platform", choices=SAMPLES)
    parser.add_argument("output", type=Path)
    parser.add_argument("--verify-existing", action="store_true",
                        help="Read stored responses and fixed materials only; do not submit model work")
    args = parser.parse_args()
    helper = Path(__file__).resolve().with_name("InspectMaterials.java")
    output = args.output.resolve()
    if (os.environ.get("WSL_DISTRO_NAME") != "FrameRead-S12" or Path.cwd().resolve() != ROOT
            or os.environ.get("DOCKER_HOST") != "unix:///var/run/docker.sock"
            or os.environ.get("DOCKER_CONFIG") != str(ROOT / "runtime/s12/docker-config")
            or any(os.environ.get(name) for name in ("DOCKER_CONTEXT", "DOCKER_TLS_VERIFY", "DOCKER_CERT_PATH"))
            or output.parent != (ROOT / "runtime/s12").resolve() or not helper.is_file()):
        parser.error("Run in the configured dedicated S12 checkout with a new direct runtime/s12 child")
    os.umask(0o077)
    if args.verify_existing:
        previous = json.loads((output / "platform-evidence.json").read_bytes())
        require(previous.get("passed") is True and previous.get("platform") == args.platform.split("-", 1)[0],
                "An existing successful run of this platform is required")
        consumed = read_materials(output, helper, previous["mediaId"], consumers=True)
        verified = {key: consumed.get(key) is True for key in ("reportUsesTimedSubtitle", "followUpUsesTimedSubtitle")}
        verified["helperSha256"] = hashlib.sha256(helper.read_bytes()).hexdigest()
        verified["boundary"] = "stored responses cross-checked against adopted material; no new model calls"
        (output / "consumption-evidence.json").write_text(json.dumps(verified, indent=2), encoding="utf-8")
        require(verified["reportUsesTimedSubtitle"] and verified["followUpUsesTimedSubtitle"],
                "Stored consumers did not both quote a matching adopted subtitle cue and time")
        print("PASS: stored report and follow-up each consume a matching adopted subtitle cue and time")
        return 0
    output.mkdir(mode=0o700)
    return 0 if run(output, helper, args.platform) else 1


if __name__ == "__main__":
    raise SystemExit(main())
