"""Measure ordinary Zhiguang read API latency with sequential or mixed GET requests."""

import argparse
import json
import math
import os
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime
from pathlib import Path
from statistics import median
from time import perf_counter, sleep
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def request(opener, url, timeout, token=None, payload=None):
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None
    if payload is not None:
        data = json.dumps(payload).encode()
        headers["Content-Type"] = "application/json"
    started = perf_counter()
    sample = {}
    value = None
    try:
        with opener.open(
            Request(url, data=data, headers=headers), timeout=timeout
        ) as response:
            sample["http"] = response.status
            raw = response.read()
        sample["bytes"] = len(raw)
        sample["ms"] = round((perf_counter() - started) * 1000, 2)
        value = json.loads(raw)
    except HTTPError as exc:
        sample.update(http=exc.code, error="HTTP error")
        exc.close()
    except (URLError, OSError, ValueError) as exc:
        sample["error"] = type(exc).__name__
    sample.setdefault("ms", round((perf_counter() - started) * 1000, 2))
    return sample, value


def measure(opener, url, timeout, token, health=False):
    sample, value = request(opener, url, timeout, token)
    if "error" in sample:
        return sample
    if health and isinstance(value, dict) and value.get("status") == "UP":
        sample["health"] = value["status"]
    elif (
        not health and isinstance(value, dict) and isinstance(value.get("items"), list)
    ):
        items = value["items"]
        if any(not isinstance(item, dict) or "id" not in item for item in items):
            return dict(sample, error="Unexpected response items")
        sample.update(
            items=len(items),
            first_id=str(items[0]["id"]) if items else None,
            cover_count=sum(bool(item.get("coverImage")) for item in items),
            has_more=value.get("hasMore"),
        )
    else:
        sample["error"] = "Unexpected response"
    return sample


def summarize(samples):
    later = samples[1:]
    successful = sorted(s["ms"] for s in later if "error" not in s)
    return {
        "first_sample": samples[0],
        "repeat_success": len(successful),
        "repeat_total": len(later),
        "repeat_p50_ms": round(median(successful), 2) if successful else None,
        "repeat_p95_ms": successful[math.ceil(len(successful) * 0.95) - 1]
        if successful
        else None,
        "samples": samples,
    }


def save_report(report, path):
    temporary = path.with_suffix(".tmp")
    temporary.write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    temporary.replace(path)


def mixed_reads(cases, base, timeout, rounds):
    # Replay just two feed pages and two authenticated queries per round.
    names = list(cases)[:4]
    if not names[-1].startswith("search_"):
        raise ValueError("Mixed reads require two different search queries")
    groups = {name: [] for name in names}

    def fetch(name):
        path, auth = cases[name]
        return measure(build_opener(NoRedirect()), base + path, timeout, auth)

    with ThreadPoolExecutor(max_workers=4) as pool:
        for _ in range(rounds):
            batch = list(pool.map(fetch, names))
            for name, sample in zip(names, batch, strict=True):
                groups[name].append(sample)
            if any("error" in sample for sample in batch):
                break
            sleep(0.25)
    return {name: summarize(samples) for name, samples in groups.items()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default="http://127.0.0.1:8080")
    parser.add_argument(
        "--accounts",
        type=Path,
        help="Private demo accounts.json for a single password login",
    )
    parser.add_argument("--account", default="xin")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--samples", type=int, default=7)
    parser.add_argument("--timeout", type=float, default=12)
    parser.add_argument(
        "--comments",
        type=int,
        action="append",
        help="Also time a comment thread by post ID",
    )
    parser.add_argument(
        "--query", action="append", help="Override the default search queries"
    )
    parser.add_argument(
        "--mixed",
        action="store_true",
        help="Instead run 4 concurrent reads per round, stopping on errors",
    )
    args = parser.parse_args()
    base = args.base.rstrip("/")
    if urlsplit(base).hostname not in ("127.0.0.1", "localhost", "::1"):
        parser.error("Use a local application endpoint")
    if not 2 <= args.samples <= 20 or args.timeout <= 0:
        parser.error("Set 2 to 20 samples and a positive timeout")
    opener = build_opener(NoRedirect())
    token = os.environ.get("ZG_BENCH_TOKEN")
    if args.accounts and not token:
        account = json.loads(args.accounts.read_text(encoding="utf-8"))[args.account]
        sample, result = request(
            opener,
            base + "/api/v1/auth/login",
            args.timeout,
            payload={
                "identifierType": "EMAIL",
                "identifier": account["email"],
                "password": account["password"],
            },
        )
        if "error" in sample:
            parser.exit(1, f"Demo login failed: {sample}\n")
        if str(result["user"]["id"]) != str(account["id"]):
            parser.exit(1, "Demo login user does not match the selected account\n")
        token = result["token"]["accessToken"]
    if not token:
        parser.error(
            "Provide --accounts or set ZG_BENCH_TOKEN for authenticated search"
        )

    cases = {
        "feed_page_1": ("/api/v1/knowposts/feed?page=1&size=20", None),
        "feed_page_2": ("/api/v1/knowposts/feed?page=2&size=20", None),
    }
    for query in args.query or ["咖啡", "收纳", "Java", "a"]:
        cases["search_" + query] = (
            "/api/v1/search?" + urlencode({"q": query, "size": 20}),
            token,
        )
    for pid in args.comments or []:
        cases[f"comments_{pid}"] = (f"/api/v1/knowposts/{pid}/comments?limit=10", None)
    cases["health"] = ("/actuator/health", None)
    report = {
        "base": base,
        "started_at": datetime.now(UTC).isoformat(),
        "samples_per_case": args.samples,
        "timeout_seconds": args.timeout,
        "cases": {},
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    if args.mixed:
        report["concurrency"] = 4
        report["cases"] = mixed_reads(cases, base, args.timeout, args.samples)
        cases = {}
    for name, (path, auth) in cases.items():
        samples = []
        for _ in range(min(3, args.samples) if name == "health" else args.samples):
            samples.append(
                measure(
                    opener, base + path, args.timeout, auth, health=name == "health"
                )
            )
            sleep(0.12)
        result = summarize(samples)
        report["cases"][name] = result
        print(
            name,
            {key: value for key, value in result.items() if key != "samples"},
            flush=True,
        )
        save_report(report, args.output)
    report["finished_at"] = datetime.now(UTC).isoformat()
    save_report(report, args.output)
    return int(
        any(
            "error" in sample
            for result in report["cases"].values()
            for sample in result["samples"]
        )
    )


if __name__ == "__main__":
    raise SystemExit(main())
