"""Extend the local Chinese Q&A sample using the public Stack Exchange API."""
import argparse
from collections import Counter
import gzip
from io import BytesIO
from itertools import chain
import json
import time
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from urllib.error import HTTPError, URLError

from build import CONTACT, clean, reject, units
from collect_qa import (
    API, DEFAULT_LOCAL, EXCLUDED_TITLE, FILTER, IMAGE_REQUIRED, ReferenceUnavailable,
    get_questions, record, redact_ip, reference_month,
)

CACHE = DEFAULT_LOCAL / "raw/extra_qa"
OUTPUT = DEFAULT_LOCAL / "input/extra_qa.jsonl"
MAX_CACHE = 26_000_000
MAX_BODY_UNITS = 900_000
# Selected after reviewing the new reference desk archives. General topic filters
# alone can admit context-dependent discussions or debate threads.
REFERENCE_TITLES = (
    "找尋有一篇中國關於鞋子的故事", "紅外線溫度計", "第一位生於21世紀",
    "有哪些傳統相聲出自三國", "哪些傳統相聲出自三國", "關於純循環小數的減法",
    "新北市最南端", "朴子市是不是", "關於三個相等角", "日本铁路车票",
    "各位所在的地方的小學教育", "請問白話文運動", "哪些真人真事題材的華語電影",
    "本届世界杯的国际公共信号", "有兩邊等長的梯形", "詢問一篇科幻小說",
    "香港的漢語字詞典", "地區詞詞典", "日头饼是不是太阳饼",
)


def fetch(key, url, allow_network):
    path = CACHE / (key + ".json")
    if path.exists():
        return json.loads(path.read_text(encoding="utf-8"))
    if not allow_network:
        return None
    remaining = MAX_CACHE - sum(file.stat().st_size for file in CACHE.iterdir())
    limit = min(2_000_000, remaining)
    if limit <= 0:
        raise ValueError("Local API cache limit reached")
    request = Request(url, headers={"User-Agent": "ZhiguangCorpus/1.1 (local research corpus)"})
    with urlopen(request, timeout=12) as response:
        data = response.read(limit + 1)
        if response.headers.get("Content-Encoding") == "gzip" or data.startswith(b"\x1f\x8b"):
            with gzip.GzipFile(fileobj=BytesIO(data)) as stream:
                data = stream.read(limit + 1)
    if len(data) > limit:
        raise ValueError("API payload exceeds local cache budget")
    payload = json.loads(data)
    if "items" not in payload:
        raise ValueError(payload.get("error_message", "Unexpected API response"))
    # Keep usable responses even when the service asks us to stop issuing requests.
    path.write_bytes(data)
    if payload.get("backoff") or payload.get("quota_remaining", 1) < 2:
        raise ValueError("API requested backoff or has insufficient quota")
    time.sleep(1)
    return payload


def pages(allow_network):
    existing = DEFAULT_LOCAL / "raw/qa"
    for page in range(1, 16):
        if all((existing / f"{name}-{page}.json").exists() for name in ("votes", "licenses")):
            yield from get_questions(existing, page)["items"]
    for sort, order, numbers in (
        ("creation", "desc", range(1, 9)),
        ("creation", "asc", range(1, 9)),
        ("votes", "desc", range(16, 26)),
    ):
        for page in numbers:
            key = f"{sort}-{order}-{page}"
            params = urlencode({"site": "chinese", "pagesize": 100, "page": page,
                                "sort": sort, "order": order, "filter": FILTER})
            response = fetch(key, f"{API}?{params}", allow_network)
            if response is None:
                continue
            questions = response["items"]
            if questions:
                ids = ";".join(str(question["question_id"]) for question in questions)
                licenses = fetch(key + "-licenses",
                                 f"https://api.stackexchange.com/2.3/posts/{ids}?site=chinese&pagesize=100",
                                 allow_network)
                if licenses is not None:
                    by_id = {post["post_id"]: post.get("content_license") for post in licenses["items"]}
                    for question in questions:
                        question["content_license"] = by_id.get(question["question_id"])
                    yield from questions
            print(f"{key} checked", flush=True)
            if not response.get("has_more"):
                break


def archived_threads(allow_network):
    for year, months in ((2026, range(1, 12)), (2022, range(12, 5, -1))):
        for month in months:
            remaining = MAX_CACHE - sum(file.stat().st_size for file in CACHE.iterdir())
            try:
                records = reference_month(CACHE, year, month, allow_network and remaining >= 5_300_000)
                yield from (item for item in records if item["title"].startswith(REFERENCE_TITLES))
            except (ReferenceUnavailable, HTTPError, URLError, TimeoutError) as error:
                print(error, flush=True)
                allow_network = False


def exchange_threads(allow_network):
    try:
        for question in pages(allow_network):
            item = record(question, 50, .22)
            if item:
                yield item
    except (HTTPError, URLError, TimeoutError, ValueError) as error:
        print(f"Stopped Stack Exchange API requests. {error}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--collect", action="store_true", help="Fetch missing API pages")
    parser.add_argument("--cached-reference", action="store_true", help="Keep Wikipedia requests offline")
    args = parser.parse_args()
    CACHE.mkdir(parents=True, exist_ok=True)
    existing = set()
    with (DEFAULT_LOCAL / "input/qa.jsonl").open(encoding="utf-8") as file:
        existing.update(json.loads(line)["id"] for line in file)

    rows = {}
    body_units = 0
    for item in chain(archived_threads(args.collect and not args.cached_reference), exchange_threads(args.collect)):
        if item["id"] in existing or item["id"] in rows:
            continue
        if EXCLUDED_TITLE.search(item["title"]) or IMAGE_REQUIRED.search(item["body"]):
            continue
        if any(redact_ip(credit["author"]) != credit["author"] or CONTACT.search(credit["author"])
               for credit in item["credits"]):
            continue
        validated = dict(item, group="qa")
        clean(validated)
        if reject(validated):
            continue
        length = units(validated["body"])
        if body_units + length > MAX_BODY_UNITS:
            break
        body_units += length
        rows[item["id"]] = dict(item, body=validated["body"])
    if not rows:
        raise SystemExit("No remaining Q&A passed selection")
    temporary = OUTPUT.with_suffix(".tmp")
    with temporary.open("w", encoding="utf-8") as file:
        for item in rows.values():
            file.write(json.dumps(item, ensure_ascii=False) + "\n")
    temporary.replace(OUTPUT)
    print(f"rows={len(rows)} UTF-16 units={body_units} categories={Counter(row['category'] for row in rows.values())}")


if __name__ == "__main__":
    main()
