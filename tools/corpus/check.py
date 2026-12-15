"""Verify all articles, UTF-16 spans, frozen search results and preview against one export."""
import argparse
import hashlib
import json
import sqlite3

from pathlib import Path
from build import HOME, digest, reject, stats, units
from passages import snapshot


def require(ok, message):
    if not ok:
        raise ValueError(message)


def check(home):
    report = json.loads((home / "stats.json").read_text("utf-8"))
    articles = (home / "articles.jsonl").read_bytes()
    fingerprint = hashlib.sha256(articles).hexdigest()
    require(fingerprint == report["sha256"], "Mixed dataset versions")
    rows = [json.loads(line) for line in articles.splitlines()]
    core = [r for r in rows if r["core"]]
    require(report["all"] == stats(rows) and report["core"] == stats(core), "Invalid statistics")
    social = [r for r in rows if r.get("batch") == "social"]
    if social or "social" in report:
        require(report.get("social") == stats(social) and all(not r["core"] for r in social), "Invalid new batch")
    require(report["core"]["buckets"] == [160, 220, 90, 30], "Core split changed")
    require(core == [json.loads(line) for line in (home / "core500.jsonl").read_bytes().splitlines()],
            "Core subset mismatch")
    require(len({r["category"] for r in rows}) >= 15, "Too few categories")
    require(sum(r["kind"] == "问答" for r in rows) >= 100, "Too few Q&A records")
    require(sum(r["kind"] == "生活分享" for r in rows) >= 100, "Too few personal stories")
    for key in ("id", "sha256", "url"):
        require(len(set(r[key] for r in rows)) == len(rows), "Duplicate " + key)
    for row in rows:
        require(not reject(row) and row["sha256"] == digest(row["body"]) and
                row["units"] == units(row["body"]), "Invalid article " + row["id"])
    db = sqlite3.connect((home / "corpus.sqlite3").resolve().as_uri() + "?mode=ro", uri=True)
    db.row_factory = sqlite3.Row
    try:
        count = 0
        for r in rows:
            raw = r["body"].encode("utf-16-le")
            source = db.execute("SELECT body,sha256 FROM article WHERE id=?", (r["id"],)).fetchone()
            require(source and source[0] == r["body"] and source[1] == r["sha256"], "Source drift")
            last = 0
            for start, stop, text in db.execute(
                    "SELECT start,stop,text FROM passage WHERE doc=? ORDER BY start", (r["id"],)):
                require(0 <= start <= last < stop <= start + 800 and
                        text.encode("utf-16-le") == raw[start*2:stop*2], "Gap or invalid offset " + r["id"])
                count += 1
                last = stop
            require(last == r["units"], "Incomplete " + r["id"])
        require(tuple(db.execute("SELECT * FROM manifest").fetchone()) == (fingerprint, len(rows), count),
                "Snapshot metadata mismatch")
        require(db.execute("SELECT count(*) FROM evidence").fetchone()[0] == count, "FTS drift")
        frozen = json.loads((home / "cohorts.json").read_text("utf-8"))
        require(frozen == snapshot(db, fingerprint), "Result order or source changed")
        for q in frozen["queries"]:
            require(len(set(h["id"] for h in q["top100"])) == 100, "Duplicate search results")
    finally:
        db.close()
    html = (home / "preview.html").read_text("utf-8")
    data = html.split('id="dataset">', 1)[1].split("</script>", 1)[0]
    require(json.loads(data) == rows, "Preview mismatch")
    print(f"Verified {len(rows)} articles, {len(core)} core, {count} passages, "
          f"{len(frozen['queries'])} × 100 hits, preview and SHA-256 {fingerprint}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--home", type=Path, default=HOME)
    check(parser.parse_args().home)
