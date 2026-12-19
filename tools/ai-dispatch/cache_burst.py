#!/usr/bin/env python3
"""Compare two localhost bursts using the AI monitor's request records."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import math
import os
import re
import statistics
from threading import Barrier
import time
from urllib.error import HTTPError, URLError
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener

BASE = "http://127.0.0.1:8080/api/v1"
SHA = re.compile(r"[0-9a-f]{64}", re.IGNORECASE)


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def request(path, token, body=None, stream=False, method=None):
    headers = {"Authorization": f"Bearer {token}"}
    headers["Accept"] = "text/event-stream" if stream else "application/json"
    headers["Content-Type"] = "application/json"
    req = Request(BASE + path, headers=headers, method=method,
                  data=json.dumps(body).encode("utf-8") if body is not None else None)
    try:
        return build_opener(ProxyHandler({}), NoRedirect()).open(req, timeout=70)
    except HTTPError as error:
        return error


def measure(token, article, question, mode, start):
    start.wait()
    started = time.monotonic()
    first = None
    rid = status = None
    error = None
    try:
        if mode == "discussion":
            response = request(f"/knowposts/{article[0]}/comments/summary", token, method="POST")
        else:
            response = request(f"/knowposts/{article[0]}/qa/answer?streamText=true", token,
                               {"question": question, "contentSha256": article[1]}, stream=True)
        with response:
            rid = response.headers.get("X-AI-Request-Id")
            if not re.fullmatch(r"[0-9a-f]{32}", rid or ""):
                rid = None
            status = response.status
            if status == 200 and mode == "reader":
                for raw in response:
                    if not raw.startswith(b"data:"):
                        continue
                    event = json.loads(raw[5:])
                    if first is None and event.get("type") in ("claim", "explanation") and event.get("text"):
                        first = round(1000 * (time.monotonic() - started), 1)
            else:
                response.read()
    except (OSError, URLError, ValueError) as exc:
        error = type(exc).__name__
    return {"rid": rid, "http": status, "firstAnswerMs": first,
            "totalMs": round(1000 * (time.monotonic() - started), 1), "transportError": error}


def attach(rows, admin):
    ids = {row["rid"] for row in rows if row["rid"] is not None}
    matched = {}
    for attempt in range(5):
        if ids <= matched.keys():
            break
        if attempt:
            time.sleep(0.3)
        with request("/ai-monitor?minutes=15", admin) as response:
            if response.status != 200:
                raise SystemExit(f"Monitor unavailable (HTTP {response.status})")
            for row in json.load(response)["recent"]:
                if row["requestId"] in ids:
                    matched[row["requestId"]] = row

    for row in rows:
        observed = matched.get(row.pop("rid"))
        row["monitorMatched"] = observed is not None
        row["outcome"] = observed["outcome"] if observed else None
        row["reason"] = observed["reason"] if observed else None
        row["cache"] = observed.get("cache") if observed else None
        calls = observed["calls"] if observed else None
        row["modelCalls"] = len(calls) if calls is not None else None
        row["missingCostCalls"] = (sum(call.get("costCny") is None for call in calls)
                                   if calls is not None else None)
        row["costCny"] = (sum(call["costCny"] for call in calls)
                          if calls is not None and row["missingCostCalls"] == 0 else None)


def stats(rows):
    totals = sorted(row["totalMs"] for row in rows)
    known = [row["costCny"] for row in rows if row["costCny"] is not None]
    cache_events = {}
    for row in rows:
        for key, value in (row["cache"] or {}).items():
            cache_events[key] = cache_events.get(key, 0) + value
    return {
        "requests": len(rows), "monitorMissing": sum(not row["monitorMatched"] for row in rows),
        "cacheMissing": sum(row["cache"] is None for row in rows), "cacheEventsKnown": cache_events,
        "medianTotalMs": statistics.median(totals), "p95TotalMs": totals[math.ceil(.95 * len(totals)) - 1],
        "success": sum(row["outcome"] == "success" for row in rows),
        "modelCallsKnown": sum(row["modelCalls"] or 0 for row in rows),
        "costKnownCny": sum(known), "costMissingRequests": len(rows) - len(known),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("article_id")
    parser.add_argument("sha256", help="SHA-256 of the current public Markdown")
    parser.add_argument("--mode", choices=("reader", "discussion"), default="reader")
    options = parser.add_mutually_exclusive_group()
    options.add_argument("--question", default="这篇文章的要点是什么？")
    options.add_argument("--long", dest="question", action="store_const", const="请概括这篇文章的核心内容，保留重要条件和结尾的补充。")
    parser.add_argument("--users", type=int, default=4)
    args = parser.parse_args()
    if not re.fullmatch(r"[1-9][0-9]{0,18}", args.article_id) or not SHA.fullmatch(args.sha256):
        parser.error("expected a positive decimal article ID and a 64-digit hexadecimal SHA-256")
    try:
        tokens = json.loads(os.environ.get("ZG_TEST_TOKENS", "[]"))
        admin = os.environ["ZG_ADMIN_TOKEN"]
        if (not isinstance(tokens, list) or not admin or
                any(not isinstance(token, str) or not token.strip() for token in tokens)):
            raise ValueError
    except (ValueError, KeyError):
        parser.error("supply ZG_TEST_TOKENS as a JSON array and ZG_ADMIN_TOKEN as a token")
    if not 1 <= args.users <= min(16, len(tokens)) or len(set(tokens[:args.users])) != args.users:
        parser.error("supply distinct access tokens for the requested 1–16 test users")
    with request("/ai-monitor/access", admin) as response:
        if response.status != 200 or not json.load(response).get("allowed"):
            parser.error("the monitor token is not authorized")
    article = (args.article_id, args.sha256)
    for batch in ("first", "repeat"):
        start = Barrier(args.users)
        with ThreadPoolExecutor(max_workers=args.users) as pool:
            futures = [pool.submit(measure, token, article, args.question, args.mode, start)
                       for token in tokens[:args.users]]
            rows = [future.result() for future in futures]
        attach(rows, admin)
        print(json.dumps({"batch": batch, "mode": args.mode, "summary": stats(rows), "requests": rows},
                         ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
