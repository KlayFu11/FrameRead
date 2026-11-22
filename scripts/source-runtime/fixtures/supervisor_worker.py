import json
import pathlib
import sys
import time


request = json.loads(pathlib.Path("/work/request.json").read_text())
case = request["fixture"]
status = pathlib.Path("/proc/self/status").read_text().splitlines()
security = {key: next(line.split(":", 1)[1].strip() for line in status if line.startswith(key + ":")) for key in ("CapEff", "CapPrm", "NoNewPrivs")}
assert int(security["CapEff"], 16) == 0 and int(security["CapPrm"], 16) == 0 and security["NoNewPrivs"] == "1"
observed = {"fixture": case, "workerSecurity": security}

if case == "deadline":
    pathlib.Path("/task/fixture-observed.json").write_text(json.dumps(observed))
    time.sleep(120)
elif case == "log":
    pathlib.Path("/task/fixture-observed.json").write_text(json.dumps(observed))
    sys.stdout.write("x" * (1048576 + 8192))
    sys.stdout.flush()
    time.sleep(120)
elif case == "task":
    pathlib.Path("/work/budget-proof").write_bytes(b"x" * 32768)
    pathlib.Path("/task/fixture-observed.json").write_text(json.dumps(observed))
    time.sleep(120)
elif case == "metadata":
    pathlib.Path("/work/worker-result.json").write_text(json.dumps({"ok": True, "fixture": "x" * 1048576}))
    pathlib.Path("/task/fixture-observed.json").write_text(json.dumps(observed))
else:
    raise ValueError("unknown fixture")
