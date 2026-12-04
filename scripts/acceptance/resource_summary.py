import argparse
import json
from datetime import datetime
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description="Correlate saved S12 API response windows and resource samples")
    parser.add_argument("api", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("resources", type=Path, nargs="+")
    args = parser.parse_args()
    api = json.loads((args.api / "api-evidence.json").read_bytes())
    if api.get("passed") is not True:
        parser.error("A successful API run is required")
    samples = []
    for directory in args.resources:
        metadata = json.loads((directory / "metadata.json").read_bytes())
        if metadata["revision"] != api["revision"]:
            parser.error("Resource and API revisions must match")
        samples.extend(json.loads(line) for line in (directory / "samples.jsonl").read_text().splitlines())
    samples.sort(key=lambda sample: sample["at"])
    result = {"revision": api["revision"], "sampleSha256": api["sampleSha256"], "windows": {},
              "boundary": "API response file mtimes bound polling windows; sampled RSS is not an absolute peak; "
                          "CPU is per surviving PID and start identity, not group total; WSL memory is shared; "
                          "one run per route, no optimization or latency SLO conclusion"}
    for name, timing in api["timings"].items():
        start = (args.api / f"{name}-submit.json").stat().st_mtime
        end = max(path.stat().st_mtime for path in args.api.glob(f"{name}-status-*.json"))
        selected = [sample for sample in samples if start <= datetime.fromisoformat(sample["at"]).timestamp() <= end]
        processes = {}
        for sample in selected:
            for process in sample["processes"]:
                key = f'{process["pid"]}:{process["started"]}'
                entry = processes.setdefault(key, {"samples": 0, "firstCpuSeconds": process["cpuSeconds"],
                                                  "lastCpuSeconds": process["cpuSeconds"], "maxSampledRssBytes": 0})
                entry["samples"] += 1
                entry["lastCpuSeconds"] = process["cpuSeconds"]
                entry["maxSampledRssBytes"] = max(entry["maxSampledRssBytes"], process["rssBytes"])
        for process in processes.values():
            process["observedCpuDeltaSeconds"] = round(process["lastCpuSeconds"] - process["firstCpuSeconds"], 3)
        result["windows"][name] = {"mediaId": timing["mediaId"], "submitToTerminalSeconds": timing["elapsedSeconds"],
            "responseWindowStartEpoch": start, "responseWindowEndEpoch": end,
            "sampleCount": len(selected), "processes": processes,
            "minSampledWslMemAvailableBytes": min((s["memory"]["MemAvailableBytes"] for s in selected), default=None),
            "minSampledWslSwapFreeBytes": min((s["memory"]["SwapFreeBytes"] for s in selected), default=None),
            "dockerSampleFailures": sum(s["dockerExit"] != 0 for s in selected),
            "limitation": "Fewer than two samples cannot measure a CPU delta" if len(selected) < 2 else None}
    with args.output.open("x", encoding="utf-8") as output:
        output.write(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result))


if __name__ == "__main__":
    main()
