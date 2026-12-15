"""Local full-text evidence index and frozen, nested result sets. No external service."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import tempfile
import unicodedata

from build import HOME, units

# Real text matches, not gold relevance annotations.
SCENARIOS = (("机场", "travel"), ("巴士", "travel"), ("食用油", "food"), ("生抽", "food"), ("生活", "life"))
LEXEMES = re.compile(r"[\u3400-\u9fff]|[a-z0-9_]+")
HEADING = re.compile(r"(?m)^#{1,6}[ \t]+(.+)$")


def tokenize(text):
    return " ".join(LEXEMES.findall(unicodedata.normalize("NFKC", text).lower()))


def split(text):
    """Bodies remain unchanged. Intervals use Java UTF-16 units and are half-open."""
    start, offset, label = 0, 0, ""
    headings = iter(HEADING.finditer(text))
    heading = next(headings, None)
    while start < len(text):
        while heading and heading.start() <= start:
            label = heading[1].strip()[:200]
            heading = next(headings, None)
        end = min(len(text), start + 800)
        if units(text[start:end]) > 800:
            end = start + len(text[start:end].encode("utf-16-le")[:1600].decode("utf-16-le", "ignore"))
        next_heading = heading.start() if heading else len(text)
        if next_heading <= end:
            end = next_heading
        elif end < len(text):
            stop = text.rfind("\n", start + (end-start)//2, end)
            if stop >= 0:
                end = stop + 1
        piece = text[start:end]
        length = units(piece)
        yield offset, offset + length, label, piece
        overlap = "" if end == next_heading else piece.encode("utf-16-le")[-200:].decode("utf-16-le", "ignore")
        start = end - len(overlap)
        offset += length - units(overlap)


def lookup(db, query, group=None, limit=10):
    words = tokenize(query)
    if not words:
        raise ValueError("Enter Chinese or alphanumeric keywords")
    # One best passage per article. Order ties by stable source ID and position.
    statement = """
      SELECT a.id, a.title, a.sha256, p.start, p.stop, p.heading, p.text, f.rank
      FROM evidence f JOIN passage p ON f.rowid=p.rowid JOIN article a ON p.doc=a.id
      WHERE evidence MATCH ? AND (? IS NULL OR a.cohort=?)
      ORDER BY f.rank, a.id, p.start
    """
    seen = set()
    for row in db.execute(statement, ('"' + words + '"', group, group)):
        if row["id"] in seen:
            continue
        seen.add(row["id"])
        yield dict(row)
        if len(seen) >= limit:
            return


def snapshot(db, fingerprint):
    items = []
    for term, group in SCENARIOS:
        hits = list(lookup(db, term, group, 100_000))
        if len(hits) < 100:
            raise ValueError(f"Only {len(hits)} hits for {term}, review corpus drift")
        items.append({"query": term, "group": group, "hits": len(hits),
                      "top100": [{k: h[k] for k in ("id", "sha256", "start", "stop")} for h in hits[:100]]})
    return {"source_sha256": fingerprint, "cutoffs": [5, 20, 50, 100], "queries": items}


def create(home, measure=False):
    articles = home / "articles.jsonl"
    fingerprint = hashlib.sha256(articles.read_bytes()).hexdigest()
    with tempfile.TemporaryDirectory(dir=home) as tmp:
        target = Path(tmp) / "corpus.sqlite3"
        db = sqlite3.connect(":memory:" if measure else target)
        db.row_factory = sqlite3.Row
        try:
            db.executescript("""
            CREATE TABLE article (id TEXT PRIMARY KEY, title TEXT, cohort TEXT, core INTEGER,
                                  sha256 TEXT UNIQUE, version TEXT, url TEXT, body TEXT);
            CREATE TABLE passage (doc TEXT, start INTEGER, stop INTEGER, heading TEXT, text TEXT,
                                   UNIQUE(doc, start), FOREIGN KEY(doc) REFERENCES article(id));
            CREATE VIRTUAL TABLE evidence USING fts5(terms,content='');
            CREATE TABLE manifest (sha256 TEXT, articles INTEGER, passages INTEGER);
            """)
            n = 0
            count = 0
            with articles.open(encoding="utf-8") as fh:
                for line in fh:
                    r = json.loads(line)
                    db.execute("INSERT INTO article VALUES(:id,:title,:group,:core,:sha256,:version,:url,:body)", r)
                    n += 1
                    for start, end, label, piece in split(r["body"]):
                        cur = db.execute("INSERT INTO passage VALUES (?,?,?,?,?)", (r["id"], start, end, label, piece))
                        db.execute("INSERT INTO evidence(rowid,terms) VALUES (?,?)", (cur.lastrowid, tokenize(piece)))
                        count += 1
            db.execute("INSERT INTO evidence(evidence) VALUES('optimize')")
            db.execute("INSERT INTO manifest VALUES (?,?,?)", (fingerprint, n, count))
            db.commit()
            if db.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
                raise ValueError("Index integrity failure")
            snapshots = snapshot(db, fingerprint)
            if measure:
                size = db.execute("PRAGMA page_count").fetchone()[0] * db.execute("PRAGMA page_size").fetchone()[0]
                print(f"{n} documents → {count} passages, estimated index {size} bytes")
                return size
            (Path(tmp) / "cohorts.json").write_text(json.dumps(snapshots, ensure_ascii=False, indent=2) + "\n",
                                                    encoding="utf-8")
        finally:
            db.close()
        target.replace(home / target.name)
        (Path(tmp) / "cohorts.json").replace(home / "cohorts.json")
        print(f"{n} documents → {count} passages", {q["query"]: q["hits"] for q in snapshots["queries"]})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--home", type=Path, default=HOME)
    parser.add_argument("--measure", action="store_true", help="Estimate SQLite size in memory without replacing files")
    parser.add_argument("--find", help="Search for a literal token sequence instead of rebuilding")
    parser.add_argument("--limit", type=int, default=5)
    args = parser.parse_args()
    if args.find:
        db = sqlite3.connect((args.home / "corpus.sqlite3").resolve().as_uri() + "?mode=ro", uri=True)
        db.row_factory = sqlite3.Row
        try:
            for hit in lookup(db, args.find, limit=args.limit):
                print(json.dumps(hit, ensure_ascii=False))
        finally:
            db.close()
    else:
        create(args.home, args.measure)
