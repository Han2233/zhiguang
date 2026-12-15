"""Build the isolated Zhiguang corpus from local source adapters. No network calls."""
import argparse
from collections import Counter, defaultdict
from hashlib import sha256
import json
from pathlib import Path
import re
import tempfile
from urllib.parse import urlsplit
import unicodedata
import zlib

ROOT = Path(__file__).resolve().parents[2]
HOME = ROOT / ".local/corpus"
INPUTS = ("life", "qa", "food", "travel", "books", "guides", "mdn")
SOCIAL = {"blogs": "life", "diary": "life", "qa": "qa", "guides": "guides", "voices": "features",
          **{f"topics{i}": "books" for i in range(6)}}
# Core 500. Redistribute a shortage only WITHIN the same length bucket.
TARGETS = [
    {"life": 34, "qa": 70, "food": 56},
    {"life": 90, "qa": 37, "food": 32, "travel": 38, "mdn": 18, "guides": 5},
    {"travel": 36, "books": 31, "life": 4, "qa": 4, "mdn": 10, "guides": 5},
    {"travel": 14, "books": 10, "guides": 5, "mdn": 1},
]
CONTACT = re.compile(
    r"(?i)(?<!\d)(?:\+?86[ -]?)?1[3-9]\d(?:[ -]?\d{4}){2}(?!\d)|"
    r"[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}|(?<!\d)\d{17}[\dX](?!\d)|"
    r"(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])"
)


def digest(text):
    return sha256(text.encode("utf-8")).hexdigest()


def units(text):
    return len(text.encode("utf-16-le")) // 2


def bucket(n):
    return sum(n > bound for bound in (1000, 8000, 32000))


def clean(r):
    b = r["body"].replace("\r\n", "\n").strip()
    if r["source"].startswith("zhwiki"):
        b = b.replace("{{safesubst:BASICPAGENAME}}", r["title"])
        b = re.sub(r"(?s)\{\|.*?\|\}", "", b)
        b = re.sub(r"\[\[([^][]+)\|([^][]+)]]", r"\2", b)
        b = b.replace("-{}-", "")
        b = re.sub(r"(?m)^\s*\|}\s*$|</?(?:ref|u|div|span|small|br)\b[^>]*>", "", b, flags=re.I)
        b = re.sub(r"[（(]\s*[）)]", "", b)
        b = re.sub(r"(?m)^#{2,6} [^\n]+\n(?=\s*#{2,6} )", "", b)
        b = re.sub(r"(?m)(?:\n\s*#{2,6} [^\n]+)+\s*\Z", "", b)
    b = re.sub(r"\n{3,}", "\n\n", b).strip()
    r["body"], n = CONTACT.subn("〔联系方式已隐去〕", b)
    r["redactions"] = n
    r["title"] = " ".join(r["title"].split())
    r["units"] = units(r["body"])
    r["sha256"] = digest(r["body"])


def reject(r):
    if any(not str(r.get(k) or "").strip() for k in
           ("id", "version", "author", "url", "source", "license", "title", "kind", "category")):
        return "missing provenance"
    url = urlsplit(r["url"])
    if url.scheme != "https" or not url.hostname or url.username or CONTACT.search(r["title"]):
        return "unsafe attribution"
    b = r["body"]
    if len(b) < 140 or len(b.encode()) > 2 * 1024 * 1024 or len(re.findall("[一-鿿]", b)) < 45:
        return "size or language"
    if re.search(r"[\x00-\x08\x0b\x0c\x0e-\x1f\ufffd]", b):
        return "damaged text"
    if r["group"] != "mdn" and re.search(r"\{\{|\[\[|\{\||<script\b|!\[.*?\]\(", b):
        return "markup"
    if r["group"] == "qa" and (len(r.get("credits", [])) < 2 or "## 提问" not in b):
        return "incomplete thread"


def shingles(text):
    # Sparse deterministic fingerprints of rolling 13-character windows.
    # Sampling by hash keeps the same windows after an insertion or deletion.
    raw = text.encode("utf-32-le")
    view = memoryview(raw)
    sample = set()
    for pos in range(0, len(raw) - 51, 4):
        code = zlib.crc32(view[pos:pos + 52])
        if code % 13 == 0:
            sample.add(code)
    return sample


def deduplicate(candidates, additions=(), social=()):
    seen, ids, urls = set(), set(), set()
    accepted, signatures, postings = [], [], defaultdict(list)
    skipped = Counter()
    # Prefer fuller coverage when an excerpt also occurs as an independent page.
    # Existing reference documents win over later near-duplicates, regardless of length.
    def ordered(items):
        return sorted(items, key=lambda row: (-row["units"], row["id"]))

    for r in ordered(candidates) + ordered(additions) + ordered(social):
        canonical = re.sub(r"[\W_]+", "", unicodedata.normalize("NFKC", r["body"]).casefold())
        key = digest(canonical)
        if r["id"] in ids or key in seen or r["url"] in urls:
            skipped["identity or body"] += 1
            continue
        sig = shingles(canonical)
        shared = Counter(i for h in sig for i in postings[h])
        if any(overlap >= max(8, 0.84 * min(len(signatures[i]), len(sig))) for i, overlap in shared.items()):
            skipped["near duplicate"] += 1
            continue
        for h in sig:
            postings[h].append(len(accepted))
        signatures.append(sig)
        accepted.append(r)
        seen.add(key)
        ids.add(r["id"])
        urls.add(r["url"])
    return accepted, skipped


def choose(rows):
    groups = defaultdict(list)
    for r in rows:
        r["core"] = False
        groups[bucket(r["units"]), r["group"]].append(r)
    for index, target in enumerate(TARGETS):
        spare = []
        missing = sum(target.values())
        for name in INPUTS:
            # Rotate subcategories so popular sections don't crowd out rarer topics.
            by_category = defaultdict(list)
            for r in groups[index, name]:
                by_category[r.get("source_section", r["category"])].append(r)
            ordered = []
            for k, entries in by_category.items():
                for depth, r in enumerate(sorted(entries, key=lambda x: digest(x["id"]))):
                    ordered.append((depth, digest(k), r["id"], r))
            # Prefer native Chinese discussions to bilingual language exercises.
            ordered.sort(key=lambda x: (x[-1]["source"] == "stackexchange-chinese", x[:3]))
            for rank, (*_, r) in enumerate(ordered):
                if rank < target.get(name, 0):
                    r["core"] = True
                    missing -= 1
                else:
                    spare.append(r)
        if missing > len(spare):
            raise ValueError(f"Bucket {index} needs {missing-len(spare)} more articles. Previous export retained.")
        for r in sorted(spare, key=lambda row: digest(row["id"]))[:missing]:
            r["core"] = True


def stats(rows):
    return {
        "count": len(rows), "units": sum(r["units"] for r in rows),
        "longest": max(r["units"] for r in rows),
        "buckets": [sum(bucket(r["units"]) == i for r in rows) for i in range(4)],
        "sources": Counter(r["source"] for r in rows),
        "kinds": Counter(r["kind"] for r in rows),
        "categories": Counter(r["category"] for r in rows),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--home", type=Path, default=HOME)
    home = parser.parse_args().home
    candidates, additions, social, rejected = [], [], [], Counter()
    legacy = {name: name for name in INPUTS}
    for prefix, mapping, group in (("", legacy, candidates), ("extra_", legacy, additions), ("social_", SOCIAL, social)):
        for name, part in mapping.items():
            path = home / "input" / (prefix + name + ".jsonl")
            if (prefix or part == "mdn") and not path.exists():
                continue
            with path.open(encoding="utf-8") as handle:
                for line in handle:
                    r = json.loads(line)
                    r["group"] = part
                    if group is social:
                        r["batch"] = "social"
                    clean(r)
                    reason = reject(r)
                    if reason:
                        rejected[reason] += 1
                        continue
                    group.append(r)
    rows, duplicates = deduplicate(candidates, additions, social)
    baseline = {r["id"] for r in candidates}
    choose([r for r in rows if r["id"] in baseline])
    for r in rows:
        if r["id"] not in baseline:
            r["core"] = False
    rows.sort(key=lambda r: (not r["core"], digest("order:" + r["id"])))
    core = [r for r in rows if r["core"]]
    report = {"all": stats(rows), "core": stats(core), "excluded": rejected,
              "duplicates": duplicates, "redactions": sum(r["redactions"] for r in rows)}
    if social:
        report["social"] = stats([r for r in rows if r.get("batch") == "social"])
    with tempfile.TemporaryDirectory(dir=home) as tmp:
        staging = Path(tmp)
        for filename, records in (("articles.jsonl", rows), ("core500.jsonl", core)):
            with (staging / filename).open("w", encoding="utf-8") as f:
                for r in records:
                    f.write(json.dumps(r, ensure_ascii=False, sort_keys=True) + "\n")
        report["sha256"] = sha256((staging / "articles.jsonl").read_bytes()).hexdigest()
        (staging / "stats.json").write_text(json.dumps(report, ensure_ascii=False, sort_keys=True, indent=2) + "\n",
                                            encoding="utf-8")
        for p in staging.iterdir():
            p.replace(home / p.name)
    print(f"{len(rows)} articles, core {len(core)} → {report['core']['buckets']}")


if __name__ == "__main__":
    main()
