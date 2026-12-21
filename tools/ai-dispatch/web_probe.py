#!/usr/bin/env python3
"""Sample ordinary localhost pages while running a separate AI burst. No model calls or writes."""
from collections import deque
from concurrent.futures import ThreadPoolExecutor
import argparse
import json
import math
import os
import statistics
import time
from urllib.parse import quote
from urllib.request import Request, ProxyHandler, build_opener

from cache_burst import BASE, NoRedirect

FEED = "/knowposts/feed?page=1&size=20"
TARGETS = (("guest", FEED), ("coffee", "/search?q=" + quote("咖啡") + "&size=20"),
           ("user", FEED), ("travel", "/search?q=" + quote("旅行") + "&size=20"))


def probe(index, token):
    name, path = TARGETS[index % len(TARGETS)]
    headers = {} if name == "guest" else {"Authorization": "Bearer " + token}
    start = time.monotonic()
    ok = False
    try:
        with build_opener(ProxyHandler({}), NoRedirect()).open(
                Request(BASE + path, headers=headers), timeout=8) as response:
            items = json.load(response)["items"]
            ids = {str(row["id"]) for row in items if row.get("id") is not None}
            ok = response.status == 200 and len(items) == len(ids) == 20
    except (OSError, ValueError, TypeError, KeyError, AttributeError):
        pass
    return name, ok, round(1000 * (time.monotonic() - start), 1)


def sample(seconds, token, check=probe, interval=.32):
    rows, pending = [], []
    recent = deque(maxlen=8)
    stop_reason = None
    with ThreadPoolExecutor(max_workers=8) as pool:
        epoch = time.monotonic()
        for seq in range(math.ceil(seconds / interval)):
            due = epoch + seq * interval
            time.sleep(max(0, due - time.monotonic()))
            for task in pending.copy():
                if task.done():
                    item = task.result()
                    rows.append(item)
                    recent.append(item[1])
                    pending.remove(task)
            if recent.count(False) >= 2 or len(pending) >= 8 or time.monotonic() - due >= interval:
                stop_reason = "unhealthy" if recent.count(False) >= 2 else "probe_backlog"
                break
            pending.append(pool.submit(check, seq, token))
        rows.extend(task.result() for task in pending)
    summary = {}
    for name, _ in TARGETS:
        values = sorted(ms for target, _, ms in rows if target == name)
        errors = sum(1 for target, ok, _ in rows if name == target and not ok)
        if values:
            summary[name] = dict(n=len(values), errors=errors, medianMs=statistics.median(values),
                                 p95Ms=values[math.ceil(.95 * len(values)) - 1])
    return {"stopped": stop_reason, "results": summary}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seconds", type=int, choices=range(4, 301), metavar="4..300", default=30)
    args = parser.parse_args()
    token = os.environ.get("ZG_TEST_TOKEN", "").strip()
    if not token or not token.isascii() or any(c.isspace() for c in token):
        parser.error("Supply one ZG_TEST_TOKEN for personal feed and search probes.")
    result = sample(args.seconds, token)
    print(json.dumps(result))
    if result["stopped"] or any(item["errors"] for item in result["results"].values()):
        raise SystemExit(1)
