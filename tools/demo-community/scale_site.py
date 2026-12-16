"""Resumable, scoped batch import for the local Zhiguang development site."""

import argparse
import base64
import fcntl
import json
import os
import random
import re
import struct
import threading
import time
import zlib
from collections import Counter
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timedelta, timezone
from hashlib import sha256
from pathlib import Path
from urllib.parse import quote, urlsplit

import pymysql
import redis
import requests
import yaml
from scale_activity import seed_activity
from scale_search import SearchIndex

CORPUS = Path(__file__).resolve().parents[2] / ".local/corpus/articles.jsonl"
SNAPSHOT = "93781490a18e173bdbc0bba015ca1d10553a122e35041c14640c6b00296fab92"
USER_COUNT, TOTAL = 1200, 12928
FIRST_ID = 270026000000000000
BASE_TIME = datetime(2026, 2, 4, 19, 15)
LOCAL = timezone(timedelta(hours=8))
SITE = "http://127.0.0.1:5173/demo-community-v1/"
EVERYDAY = ("生活分享", "生活指南", "问答", "菜谱分享")


def require(test, msg):
    if not test:
        raise RuntimeError(msg)


def digest(data):
    return sha256(data).hexdigest()


def save(path, data):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), "utf-8")
    tmp.replace(path)


def external(value):
    parsed = urlsplit(value)
    require(
        parsed.scheme == "https" and parsed.hostname and not parsed.username,
        "Unexpected attribution URL",
    )
    return quote(value, safe="%:/#?&=+.-_~")


def label(value):
    return re.sub(r"[\[\]<>*_\x60\\\r\n]", " ", value or "").strip()


def attribution(row):
    who = label(row["author"])
    source = external(row["url"])
    license_name = label(row["license"])
    if row.get("license_url"):
        license_name = f"[{license_name}]({external(row['license_url'])})"
    footer = (
        f"\n\n---\n\n[原文]({source}) · {who} · {license_name} · 测试转载，已整理排版"
    )
    credits = []
    for c in row.get("credits", []):
        link = c.get("url", "")
        name = label(c.get("author") or c.get("name"))
        if link.startswith("https://") and name and (link != row["url"] or name != who):
            credits.append(f"[{name}]({external(link)})")
    if credits:
        footer += "\n\n贡献者　" + "、".join(dict.fromkeys(credits))
    return footer


def timeline(corpus):
    check = sha256()
    rows = []
    with corpus.open("rb") as src:
        while raw := src.readline():
            row = json.loads(raw)
            require(
                digest(row["body"].encode()) == row["sha256"],
                "Source checksum mismatch",
            )
            row["offset"], row["size"] = src.tell() - len(raw), len(raw)
            rows.append(row)
            check.update(raw)
    require(
        check.hexdigest() == SNAPSHOT and len(rows) == TOTAL,
        "Expected frozen 12,928 document snapshot",
    )
    # Only backdate fixtures. The normal publication order remains in force.
    rows.sort(
        key=lambda r: (
            0 if r["kind"] in EVERYDAY else 2 if r["kind"] == "百科条目" else 1,
            digest(r["id"].encode()),
        )
    )
    authors = list(range(USER_COUNT * 3 // 4))
    rng = random.Random(12162026)
    rng.shuffle(authors)
    topics = sorted({r["category"] for r in rows})
    by_topic = {topic: authors[i :: len(topics)] for i, topic in enumerate(topics)}
    at = BASE_TIME
    for i, r in enumerate(rows):
        at -= timedelta(minutes=rng.randint(8, 43), seconds=rng.randrange(60))
        pool = by_topic[r["category"]] if rng.random() < 0.84 else authors
        author = rng.choice(pool)
        pid = FIRST_ID + i
        key = f"posts/lab26-{pid}/content.md"
        footer = attribution(r)
        text = r["body"] + footer
        require(
            len(text.encode()) < 2 * 1024 * 1024 and len(r["title"]) <= 256,
            "Post exceeds storage limit",
        )
        summary = re.sub(
            r"\s+", " ", re.sub(r"[#*\x60>\[\]{}|]", "", r["body"])
        ).strip()
        yield {
            "id": pid,
            "author": author,
            "title": r["title"],
            "category": r["category"],
            "kind": r["kind"],
            "tags": [r["category"], r["kind"]],
            "description": summary[:48] + ("…" if len(summary) > 48 else ""),
            "body": text,
            "sha": digest(text.encode()),
            "key": key,
            "status": "published",
            "visible": "public",
            "publish_time": at,
            "offset": r["offset"],
            "size": r["size"],
            "footer": footer,
        }


def profiles(rows):
    rng = random.Random(20261216)
    interests = [Counter() for _ in range(USER_COUNT)]
    for row in rows:
        interests[row["author"]][row["category"]] += 1
    first = [
        "春日",
        "晚风",
        "浅夏",
        "海盐",
        "薄荷",
        "小满",
        "初晴",
        "清晨",
        "江南",
        "过桥",
        "麦田",
        "风里",
        "旧时",
        "秋日",
        "西街",
        "桥下",
        "林间",
        "山野",
        "巷口",
        "五月",
        "八月",
        "晴天",
        "白昼",
        "南方",
        "夜航",
        "落日",
        "橘子",
        "树下",
        "雨后",
        "灯下",
        "山腰",
        "午后",
        "北岛",
        "东岸",
        "清水",
        "纸上",
        "窗边",
        "桃子",
        "微光",
        "银河",
        "一颗",
        "苏打",
        "云上",
        "月亮",
        "早安",
        "周末",
        "漫游",
        "夏夜",
        "满月",
        "岛屿",
        "小城",
    ]
    last = [
        "阿禾",
        "一帆",
        "青柚",
        "小栀",
        "椰子",
        "泡芙",
        "阿夏",
        "七七",
        "乌龙",
        "一角",
        "阿泽",
        "一朵",
        "橘猫",
        "小林",
        "日记",
        "屿安",
        "时光",
        "夏木",
        "奶盖",
        "竹影",
        "远山",
        "拾光",
        "咖啡",
        "柚子",
        "糯米",
        "白桃",
        "笔记",
        "布丁",
        "回声",
        "小鹿",
        "柠檬",
        "阿洛",
        "可颂",
        "小满",
        "圆圆",
        "阿白",
        "知秋",
        "青松",
        "小麦",
        "山茶",
        "风铃",
        "白鸽",
        "星星",
        "安安",
    ]
    names = [a + b for a in first for b in last]
    rng.shuffle(names)
    topics = sorted({r["category"] for r in rows})
    for i in range(USER_COUNT):
        tags = [t for t, _ in interests[i].most_common(2)] or rng.sample(topics, 2)
        yield (
            f"lab26{i + 1:06}",
            names[i],
            "喜欢" + "、".join(tags) + "。知光社区模拟账号。",
            json.dumps(tags, ensure_ascii=False),
            datetime(2025, 1, 1) + timedelta(days=rng.randint(0, 65)),
        )


def prepare(work, rows, corpus):
    index = work / "lab26-index.json"
    data = {
        "corpus": str(corpus.resolve()),
        "entries": {
            str(r["id"]): [r["offset"], r["size"], r["footer"], r["sha"]] for r in rows
        },
    }
    if index.exists():
        require(
            json.loads(index.read_text("utf-8")) == data,
            "Index drift, use original snapshot and plan",
        )
    else:
        save(index, data)
    print(
        "plan",
        len(rows),
        USER_COUNT,
        "index bytes",
        index.stat().st_size,
        "first",
        rows[0]["title"],
        "last time",
        rows[-1]["publish_time"],
        flush=True,
    )


def connect(settings, *, coordinator=True):
    cfg = settings["datasource"]
    url = urlsplit(cfg["url"].removeprefix("jdbc:"))
    require(url.path == "/zhiguang", "Select the Zhiguang test instance explicitly")
    db = pymysql.connect(
        host=url.hostname,
        port=url.port or 3306,
        database="zhiguang",
        user=cfg["username"],
        password=cfg["password"],
        charset="utf8mb4",
        connect_timeout=15,
        read_timeout=200,
        write_timeout=200,
        cursorclass=pymysql.cursors.DictCursor,
    )
    with db.cursor() as cur:
        cur.execute("SET SESSION net_read_timeout=180, SESSION net_write_timeout=180")
        cur.execute("SET time_zone='+08:00'")
        if not coordinator:
            cur.execute(
                "SET SESSION wait_timeout=120, SESSION innodb_lock_wait_timeout=15"
            )
            return db
        cur.execute("SELECT GET_LOCK('zhiguang.lab26',0) AS acquired")
        require(cur.fetchone()["acquired"] == 1, "Another importer owns this snapshot")
    return db


def preflight(db, work):
    path = work / "baseline.json"
    with db.cursor() as cur:
        cur.execute(
            "SELECT id,creator_id,content_sha256,status,visible,UNIX_TIMESTAMP(publish_time) AS ts "
            "FROM know_posts WHERE id NOT BETWEEN %s AND %s ORDER BY id",
            (FIRST_ID, FIRST_ID + TOTAL - 1),
        )
        before = cur.fetchall()
        if path.is_file():
            expected = json.loads(path.read_text("utf-8"))
            require(
                expected["snapshot"] == SNAPSHOT
                and all(row in before for row in expected["posts"]),
                "Original records changed; review snapshot",
            )
            return
        public = [
            r for r in before if r["status"] == "published" and r["visible"] == "public"
        ]
        require(
            len(public) == 52
            and min(r["ts"] for r in public)
            > BASE_TIME.replace(tzinfo=LOCAL).timestamp(),
            "Expected the 52-post demo baseline with newer publication dates",
        )
        cur.execute(
            "SELECT (SELECT COUNT(*) FROM users WHERE zg_id LIKE 'lab26%%') AS users,"
            "(SELECT COUNT(*) FROM know_posts WHERE id BETWEEN %s AND %s OR content_object_key LIKE 'posts/lab26-%%') AS posts,"
            "(SELECT COUNT(*) FROM demo_community_asset WHERE asset_key LIKE 'posts/lab26-%%') AS assets",
            (FIRST_ID, FIRST_ID + TOTAL - 1),
        )
        require(
            not any(cur.fetchone().values()),
            "Existing lab data without matching manifest",
        )
        save(path, {"posts": before, "snapshot": SNAPSHOT})


def create_users(db, rows):
    expected = list(profiles(rows))
    with db.cursor() as cur:
        cur.execute("SELECT COUNT(*) AS n FROM users WHERE zg_id LIKE 'lab26%'")
        if not cur.fetchone()["n"]:
            cur.executemany(
                "INSERT INTO users (zg_id,nickname,bio,tags_json,created_at) VALUES (%s,%s,%s,%s,%s)",
                expected,
            )
        cur.execute(
            "SELECT id,zg_id,nickname,tags_json AS tags FROM users WHERE zg_id LIKE 'lab26%' ORDER BY zg_id"
        )
        users = cur.fetchall()
        require(
            [(r["zg_id"], r["nickname"]) for r in users]
            == [(r[0], r[1]) for r in expected],
            "Unexpected simulated account set",
        )
    db.commit()
    for r in rows:
        user = users[r["author"]]
        r.update(
            user_id=user["id"],
            author_nickname=user["nickname"],
            author_tag_json=user["tags"],
            type="image_text",
            is_top=False,
        )
    return [u["id"] for u in users]


def stamps(cur, batch):
    cur.execute(
        "SELECT p.id,p.creator_id,p.content_sha256,p.content_object_key,p.publish_time,p.title,"
        "p.content_url, a.sha256, SHA2(a.payload,256) AS checksum FROM know_posts p "
        "LEFT JOIN demo_community_asset a ON a.asset_key=p.content_object_key "
        "WHERE p.id BETWEEN %s AND %s AND p.status='published' AND p.visible='public' ORDER BY p.id",
        (batch[0]["id"], batch[-1]["id"]),
    )
    existing = cur.fetchall()
    if existing:
        require(len(existing) == len(batch), "Unexpected existing rows within batch")
        for p, r in zip(existing, batch, strict=True):
            require(
                p["id"] == r["id"]
                and p["creator_id"] == r["user_id"]
                and p["title"] == r["title"]
                and p["content_url"] == SITE + r["key"]
                and p["content_object_key"] == r["key"]
                and p["content_sha256"] == p["sha256"] == p["checksum"] == r["sha"]
                and p["publish_time"] == r["publish_time"],
                "Conflicting article or body",
            )
    return len(existing)


def insert_batch(db, batch):
    with db.cursor() as cur:
        if not stamps(cur, batch):
            # The server expands each MySQL COMPRESS-format value into the original UTF-8 bytes.
            # Construct placeholders only: a nontrivial VALUES expression disables PyMySQL batching.
            def flush():
                if values:
                    cur.execute(
                        "INSERT INTO demo_community_asset(asset_key,mime,sha256,payload) VALUES "
                        + ",".join(values),
                        args,
                    )
                    values.clear()
                    args.clear()

            values, args, size = [], [], 0
            for r in batch:
                body = r["body"].encode()
                compressed = struct.pack("<I", len(body)) + zlib.compress(body)
                if size + len(compressed) > 38000:
                    flush()
                    size = 0
                size += len(compressed)
                values.append("(%s,'text/markdown',%s,UNCOMPRESS(FROM_BASE64(%s)))")
                args.extend((r["key"], r["sha"], base64.b64encode(compressed)))
            flush()
            cur.executemany(
                "INSERT INTO know_posts(id,creator_id,title,description,tags,content_url,content_object_key,"
                "content_size,content_sha256,img_urls,type,status,visible,create_time,update_time,publish_time) "
                "VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)",
                [
                    (
                        r["id"],
                        r["user_id"],
                        r["title"],
                        r["description"],
                        json.dumps(r["tags"], ensure_ascii=False),
                        SITE + r["key"],
                        r["key"],
                        len(r["body"].encode()),
                        r["sha"],
                        "[]",
                        "image_text",
                        "published",
                        "public",
                        r["publish_time"] - timedelta(minutes=12),
                        r["publish_time"],
                        r["publish_time"],
                    )
                    for r in batch
                ],
            )
            scopes = (
                {"public"}
                | {"mine:" + str(r["user_id"]) for r in batch}
                | {"source:" + str(r["id"]) for r in batch}
            )
            cur.executemany(
                "INSERT INTO know_post_feed_versions(scope_key,revision) VALUES (%s,%s) "
                "ON DUPLICATE KEY UPDATE revision=revision+1",
                [(k, 1) for k in sorted(scopes)],
            )
            require(stamps(cur, batch) == len(batch), "Batch verification failed")
    db.commit()


def check_body(row):
    response = requests.get(SITE + row["key"], allow_redirects=False, timeout=5)
    require(
        response.status_code == 200 and digest(response.content) == row["sha"],
        "Local article route or checksum failed",
    )


def open_services(settings):
    redis_cfg = settings["data"]["redis"]
    cache = redis.Redis(
        host=redis_cfg["host"],
        port=redis_cfg["port"],
        password=redis_cfg.get("password"),
        db=redis_cfg.get("database", 0),
        socket_timeout=55,
        socket_connect_timeout=10,
    )
    require(cache.ping(), "Redis unreachable")
    return cache, SearchIndex(settings["elasticsearch"], naive_timezone=LOCAL)


def run_batch(db, cache, search, users, rows, start, end):
    batch = rows[start:end]
    check_body(batch[-1])
    t = time.monotonic()
    insert_batch(db, batch)
    sql = time.monotonic()
    print(start, end, "mysql", round(sql - t, 2), flush=True)
    activity = seed_activity(db, cache, users, batch, seed_follows=(start == 0))
    act = time.monotonic()
    print(start, end, "activity", activity, round(act - sql, 2), flush=True)
    es = search.upsert(batch, max_docs=250, max_bytes=1_250_000)
    require(es["verified"] == len(batch), "Index verification incomplete")
    return {
        "start": start,
        "end": end,
        "activity": activity,
        "search": es,
        "elapsed": round(time.monotonic() - t, 2),
    }


def plan_ranges(state, until, batch_size):
    """Retain partial transaction boundaries, including out-of-order completions."""
    if state.get("pending") is not None:
        state["ranges"] = [[state["complete"], state.pop("pending")]]
    jobs = state.setdefault("ranges", [])
    finished = [[b["start"], b["end"]] for b in state["batches"]]
    high = 0
    for lo, hi in sorted(finished + jobs):
        require(lo == high and lo < hi <= TOTAL, "Corrupt or overlapping batch ranges")
        high = hi
    require(
        state["complete"] == (jobs[0][0] if jobs else high) and jobs == sorted(jobs),
        "Inconsistent checkpoint",
    )
    require(not jobs or high <= until, "Resume with original or larger target")
    jobs.extend([n, min(n + batch_size, until)] for n in range(high, until, batch_size))
    return jobs


def execute(work, settings, rows, until, batch_size, workers):
    state_path = work / "progress.json"
    state = (
        json.loads(state_path.read_text())
        if state_path.exists()
        else {"complete": 0, "batches": []}
    )
    require(
        1 <= until <= TOTAL and 1 <= batch_size <= 1000 and 1 <= workers <= 12,
        "Bad batch bound",
    )
    check_body(rows[0])
    jobs = plan_ranges(state, until, batch_size)
    cache, search = open_services(settings)
    with connect(settings) as coordinator:
        preflight(coordinator, work)
        users = create_users(coordinator, rows)
        print("accounts", len(users), "range", users[0], users[-1], flush=True)
        save(state_path, state)

        def record(stats):
            jobs.remove([stats["start"], stats["end"]])
            state["batches"].append(stats)
            state["batches"].sort(key=lambda item: item["start"])
            state["complete"] = jobs[0][0] if jobs else state["batches"][-1]["end"]
            save(state_path, state)
            print(
                "verified",
                stats["end"],
                "batch seconds",
                stats["elapsed"],
                "total",
                sum(b["end"] - b["start"] for b in state["batches"]),
                flush=True,
            )

        # Finish the pilot (including the social graph) before parallel jobs.
        if jobs and jobs[0][0] == 0:
            record(run_batch(coordinator, cache, search, users, rows, *jobs[0]))
        local = threading.local()
        sockets = []

        def run(job):
            for attempt in range(4):
                try:
                    if not hasattr(local, "db"):
                        local.db = connect(settings, coordinator=False)
                        sockets.append(local.db)
                    if not hasattr(local, "es"):
                        local.es = SearchIndex(
                            settings["elasticsearch"], naive_timezone=LOCAL
                        )
                    return run_batch(local.db, cache, local.es, users, rows, *job)
                except (
                    pymysql.OperationalError,
                    redis.ConnectionError,
                    redis.TimeoutError,
                    requests.Timeout,
                    requests.ConnectionError,
                    RuntimeError,
                ) as exc:
                    transient = (
                        not isinstance(exc, RuntimeError)
                        or "transport failed" in str(exc)
                        or bool(
                            re.search(r"(HTTP |status )(429|502|503|504)\b", str(exc))
                        )
                    )
                    if not transient or attempt == 3:
                        raise
                    if hasattr(local, "db"):
                        if local.db.open:
                            local.db.close()
                        del local.db
                    print("retry", job, type(exc).__name__, flush=True)
                    time.sleep(3 * (attempt + 1))

        try:
            with ThreadPoolExecutor(max_workers=workers) as pool:
                futures = [pool.submit(run, job) for job in list(jobs)]
                failure = None
                for future in as_completed(futures):
                    if future.cancelled():
                        continue
                    try:
                        record(future.result())
                    except Exception as exc:  # noqa: BLE001 - propagate after in-flight batches finish
                        failure = exc
                        for other in futures:
                            other.cancel()
                if failure:
                    raise failure
        finally:
            for conn in sockets:
                if conn.open:
                    conn.close()
        require(
            state["complete"] >= until,
            "Incomplete import, inspect progress.json before resuming.",
        )


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--config", type=Path, default=os.getenv("ZG_CONFIG"))
    p.add_argument("--work", type=Path, default=os.getenv("ZG_WORK"))
    p.add_argument("--corpus", type=Path, default=CORPUS)
    p.add_argument("--apply-until", type=int)
    p.add_argument("--batch-size", type=int, default=100)
    p.add_argument("--workers", type=int, default=3)
    args = p.parse_args()
    os.umask(0o077)
    if not args.work or (args.apply_until is not None and not args.config):
        p.error("Supply a private work path and the test config when applying")
    args.work.mkdir(parents=True, exist_ok=True)
    with (args.work / ".import.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        rows = list(timeline(args.corpus))
        prepare(args.work, rows, args.corpus)
        if args.apply_until is not None:
            execute(
                args.work,
                yaml.safe_load(args.config.read_text())["spring"],
                rows,
                args.apply_until,
                args.batch_size,
                args.workers,
            )


if __name__ == "__main__":
    main()
