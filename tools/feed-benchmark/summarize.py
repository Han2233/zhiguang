"""Combine benchmark result.json files into a compact, path-free report."""
import json
import math
import re
import statistics
import sys
from pathlib import Path


def elapsed_summary(times):
    def stats(column):
        samples = sorted(row[column] for row in times)
        return {
            "median_ms": round(statistics.median(samples), 3),
            "p95_ms": round(samples[math.ceil(.95 * len(samples)) - 1], 3),
        }
    return {"pairs": len(times), "per_item": stats(0), "batched": stats(1)}


def compact(result):
    profiles = result["command_profile"]
    for pair in profiles:
        if pair["sequential"]["clientCommands"] != {"GET": 20, "GETBIT": 40} or pair["batch"]["clientCommands"] != {"MGET": 1, "EVAL": 1}:
            raise ValueError("Unexpected Redis command profile")
    bursts = result["cold_page"]
    if any(p["bypass"]["contentMapperCalls"] != 100 or p["cache"] !=
           {"contentMapperCalls": 1, "revisionMapperCalls": 100, "callers": 100} for p in bursts):
        raise ValueError("Unexpected cold-page measurement")
    times = [[row["sequential"]["ms"], row["batch"]["ms"]] for row in result["counter_comparison"]]
    return {
        "git": result["git"], "redis": result["redis_version"].split()[2].removeprefix("v="),
        "java": result["java"], "measured_at_utc": result["started_at"],
        "observed_command_pairs": len(profiles),
        "per_item_client_commands": profiles[0]["sequential"]["clientCommands"],
        "batched_client_commands": profiles[0]["batch"]["clientCommands"],
        "cold_pairs": len(bursts), "callers_per_burst": bursts[0]["cache"]["callers"],
        "bypass_content_mapper_calls_each_round": 100, "cached_content_mapper_calls_each_round": 1,
        "cached_revision_mapper_calls_each_round": 100, "tiers": result["tier_checks"],
        "timing": elapsed_summary(times), "per_item_and_batched_ms": times,
    }


def main():
    if len(sys.argv) < 2:
        raise SystemExit("Usage: python3 summarize.py RUN1/result.json [RUN2/result.json ...]")
    runs = [compact(json.loads(Path(name).read_text())) for name in sys.argv[1:]]
    all_times = [row for run in runs for row in run["per_item_and_batched_ms"]]
    text = json.dumps({"all_runs": elapsed_summary(all_times), "runs": runs}, indent=2)
    print(re.sub(r"\[\s+([\d.]+),\s+([\d.]+)\s+\]", r"[\1, \2]", text))


if __name__ == "__main__":
    main()
