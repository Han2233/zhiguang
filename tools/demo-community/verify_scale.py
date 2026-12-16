"""Read-only SQL and Redis audit of the seeded Zhiguang community."""

import argparse
import json
import os
from collections import Counter, defaultdict
from hashlib import sha256
from pathlib import Path
from urllib.parse import urlsplit

import pymysql
import redis
import requests
import yaml
from scale_search import SearchIndex
from scale_site import FIRST_ID, SITE, SNAPSHOT, TOTAL, profiles, timeline

# Batch by post and compare all observed bitmap shards, including any genuine
# reactions whose users live outside the import's chunk.
READ_COUNTS = """
local result={}
for i,id in ipairs(ARGV) do
    local key='cnt:v1:knowpost:'..id
    local length=redis.call('STRLEN',key)
    local saved={-1,-1}
    if length==20 then
        saved=redis.call('BITFIELD_RO',key,'GET','u32',32,'GET','u32',64)
    end
    local found={0,0}
    local imported={0,0}
    local shards={}
    for field in string.gmatch(KEYS[i], '[^,]+') do table.insert(shards,field) end
    for j,kind in ipairs({'like','fav'}) do
        for _,shard in ipairs(shards) do
            local bits=redis.call('BITCOUNT','bm:'..kind..':knowpost:'..id..':'..shard)
            found[j]=found[j]+bits
            if shard=='0' then imported[j]=imported[j]+bits end
        end
    end
    result[i]={length,saved[1],saved[2],found[1],found[2],imported[1],imported[2]}
end
return result
"""


def verify_sql(settings, work, plan, until, report, error):
    cfg = settings["datasource"]
    url = urlsplit(cfg["url"].removeprefix("jdbc:"))
    if url.path != "/zhiguang":
        raise ValueError("Select the Zhiguang test instance explicitly")
    baseline = json.loads((work / "baseline.json").read_text())
    last_id = plan[until - 1]["id"]
    with (
        pymysql.connect(
            host=url.hostname,
            port=url.port or 3306,
            database="zhiguang",
            user=cfg["username"],
            password=cfg["password"],
            charset="utf8mb4",
            read_timeout=180,
            connect_timeout=15,
            cursorclass=pymysql.cursors.DictCursor,
        ) as db,
        db.cursor() as cur,
    ):
        cur.execute("SET time_zone='+08:00'")
        cur.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
        cur.execute(
            "SELECT id,creator_id,content_sha256,status,visible,UNIX_TIMESTAMP(publish_time) AS ts "
            "FROM know_posts WHERE id NOT BETWEEN %s AND %s ORDER BY id",
            (FIRST_ID, FIRST_ID + TOTAL - 1),
        )
        seen = {r["id"]: r for r in cur.fetchall()}
        expected = baseline["posts"]
        report["baseline"] = {
            "records": len(expected),
            "matched": sum(seen.get(r["id"]) == r for r in expected),
            "manifest_sha256": sha256(
                (work / "baseline.json").read_bytes()
            ).hexdigest(),
        }
        if baseline["snapshot"] != SNAPSHOT or report["baseline"]["matched"] != len(
            expected
        ):
            error("baseline")
        cur.execute(
            "SELECT id,zg_id,nickname FROM users WHERE zg_id LIKE 'lab26%' ORDER BY zg_id"
        )
        users = cur.fetchall()
        if [(u["zg_id"], u["nickname"]) for u in users] != [
            (r[0], r[1]) for r in profiles(plan)
        ]:
            error("accounts")
        plan = plan[:until]
        user_ids = [u["id"] for u in users]
        if any(not 0 < uid < 32768 for uid in user_ids):
            error("account bitmap chunk")
        report["accounts"] = len(users)
        cur.execute(
            "SELECT COUNT(*) AS published, COUNT(DISTINCT creator_id) AS authors, "
            "(SELECT COUNT(*) FROM users) AS accounts FROM know_posts "
            "WHERE status='published' AND visible='public'"
        )
        report["site"] = cur.fetchone()
        cur.execute(
            "SELECT COUNT(*) AS n FROM know_posts WHERE status='published' AND visible='public' "
            "AND publish_time > %s",
            (plan[0]["publish_time"],),
        )
        report["public_before_imported"] = cur.fetchone()["n"]
        indexed_accounts = {u["zg_id"]: u["id"] for u in users}
        valid_articles = 0
        for start in range(0, len(plan), 500):
            batch = plan[start : start + 500]
            cur.execute(
                "SELECT p.id,p.creator_id,p.title,p.status,p.visible,p.content_object_key,p.content_url,"
                "p.content_sha256,p.content_size,p.publish_time,p.img_urls,p.is_top,"
                "a.sha256,a.mime,SHA2(a.payload,256) AS actual_sha, LENGTH(a.payload) AS bytes "
                "FROM know_posts p LEFT JOIN demo_community_asset a ON a.asset_key=p.content_object_key "
                "WHERE p.id BETWEEN %s AND %s",
                (batch[0]["id"], batch[-1]["id"]),
            )
            found = {r["id"]: r for r in cur.fetchall()}
            for post in batch:
                pid = post["id"]
                row = found.get(pid)
                if not row:
                    error("missing article", pid)
                elif (
                    row["creator_id"]
                    != indexed_accounts.get(f"lab26{post['author'] + 1:06}")
                    or row["title"] != post["title"]
                    or row["status"] != "published"
                    or row["visible"] != "public"
                    or row["content_object_key"] != post["key"]
                    or row["content_url"] != SITE + post["key"]
                    or row["publish_time"] != post["publish_time"]
                    or row["is_top"]
                    or json.loads(row["img_urls"] or "null") != []
                    or row["content_size"] != len(post["body"].encode())
                    or not row["mime"]
                    or row["bytes"] != row["content_size"]
                    or {row["content_sha256"], row["sha256"], row["actual_sha"]}
                    != {post["sha"]}
                ):
                    error("article or asset mismatch", pid)
                else:
                    valid_articles += 1
        report["verified_articles"] = valid_articles
        cur.execute(
            "SELECT COUNT(*) AS n FROM demo_community_asset WHERE asset_key LIKE 'posts/lab26-%'"
        )
        report["all_lab_assets"] = cur.fetchone()["n"]
        cur.execute(
            "SELECT COUNT(*) AS n FROM know_posts WHERE content_object_key LIKE 'posts/lab26-%'"
        )
        report["all_lab_posts"] = cur.fetchone()["n"]
        if len(plan) == TOTAL and (
            report["all_lab_assets"] != TOTAL or report["all_lab_posts"] != TOTAL
        ):
            error("extra or missing posts/assets")

        relations = []
        for table in ("following", "follower"):
            cur.execute(
                f"SELECT r.from_user_id,r.to_user_id,r.rel_status FROM {table} r "
                "JOIN users u ON r.from_user_id=u.id JOIN users v ON r.to_user_id=v.id "
                "WHERE u.zg_id LIKE 'lab26%' AND v.zg_id LIKE 'lab26%'"
            )
            relations.append(
                {
                    (r["from_user_id"], r["to_user_id"]): r["rel_status"]
                    for r in cur.fetchall()
                }
            )
        if relations[0] != relations[1]:
            error("following/follower mirror mismatch")
        active = {edge for edge, status in relations[0].items() if status == 1}
        if any(u == v for u, v in active):
            error("self follow")
        report["relations"] = {
            "active": len(active),
            "mutual_pairs": sum((v, u) in active for u, v in active) // 2,
            "mirror_match": relations[0] == relations[1],
        }
        cur.execute("SHOW TABLES LIKE 'knowpost_comment'")
        if not cur.fetchone():
            report["comments"] = {"available": False}
            return
        cur.execute(
            "SELECT COUNT(*) AS live, COALESCE(SUM(c.parent_id IS NOT NULL),0) AS replies,"
            "COALESCE(SUM(u.zg_id LIKE 'lab26%%'),0) AS cohort,"
            "COALESCE(SUM(c.parent_id IS NOT NULL AND (r.id IS NULL OR p.id IS NULL)),0) AS invalid_threads "
            "FROM knowpost_comment c LEFT JOIN users u ON c.author_id=u.id "
            "LEFT JOIN knowpost_comment r ON c.root_id=r.id AND c.post_id=r.post_id AND r.root_id IS NULL "
            "LEFT JOIN knowpost_comment p ON c.parent_id=p.id AND c.post_id=p.post_id "
            "AND (p.id=c.root_id OR p.root_id=c.root_id) "
            "WHERE c.deleted_at_ms IS NULL AND c.post_id BETWEEN %s AND %s",
            (FIRST_ID, last_id),
        )
        counts = {k: int(v) for k, v in cur.fetchone().items()}
        report["comments"] = dict(available=True, **counts)
        if counts["invalid_threads"]:
            error("invalid comment parent or root")


def verify_redis(settings, plan, report, error):
    cfg = settings["data"]["redis"]
    last = plan[-1]["id"]
    shards_by_post = defaultdict(set)
    totals = Counter()
    with redis.Redis(
        host=cfg["host"],
        port=cfg.get("port", 6379),
        password=cfg.get("password"),
        db=cfg.get("database", 0),
        socket_timeout=60,
        socket_connect_timeout=10,
    ) as client:
        for key in client.scan_iter(
            match=f"bm:*:knowpost:{str(FIRST_ID)[:12]}*", count=1000
        ):
            _, metric, _, pid, shard = key.decode().split(":")
            if FIRST_ID <= int(pid) <= last and metric in ("like", "fav"):
                shards_by_post[int(pid)].add(shard)
        for start in range(0, len(plan), 250):
            ids = [post["id"] for post in plan[start : start + 250]]
            groups = [",".join(sorted(shards_by_post[pid] | {"0"})) for pid in ids]
            rows = client.eval_ro(READ_COUNTS, len(ids), *groups, *ids)
            for pid, (
                length,
                likes,
                favs,
                like_bits,
                fav_bits,
                chunk_likes,
                chunk_favs,
            ) in zip(ids, rows, strict=True):
                totals.update(
                    like=like_bits,
                    fav=fav_bits,
                    chunk0_like=chunk_likes,
                    chunk0_fav=chunk_favs,
                )
                if length == 20 and (likes, favs) == (like_bits, fav_bits):
                    totals["verified"] += 1
                else:
                    error(
                        "Redis SDS or bitmap mismatch",
                        [pid, length, likes, like_bits, favs, fav_bits],
                    )
    report["redis"] = dict(totals)


def verify_search(settings, work, until, report, error):
    progress = json.loads((work / "progress.json").read_text())
    verified = 0
    for batch in sorted(progress["batches"], key=lambda b: b["start"]):
        if verified >= until:
            break
        if (
            batch["start"] != verified
            or batch["end"] - verified != batch["search"]["verified"]
        ):
            error("incomplete bulk readback")
            break
        verified = batch["end"]
    index = SearchIndex(settings["elasticsearch"])
    query = {"range": {"content_id": {"gte": FIRST_ID, "lt": FIRST_ID + until}}}
    result = index._request("POST", "/_count", json={"query": query})
    report["search"] = {
        "indexed": result["count"],
        "verified_at_import": min(until, verified),
    }
    if result["count"] != until or result["_shards"]["failed"] or verified < until:
        error("incomplete search index")


def verify_local(plan, report, error):
    # No HTTP proxy, no login, no outgoing requests to article sources.
    seen = 0
    with requests.Session() as session:
        session.trust_env = False
        for post in plan:
            res = session.get(SITE + post["key"], timeout=5, allow_redirects=False)
            if res.status_code != 200 or sha256(res.content).hexdigest() != post["sha"]:
                error("local body mismatch", post["id"])
            else:
                seen += 1
    report["local_bodies"] = seen


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, default=os.getenv("ZG_CONFIG"))
    parser.add_argument("--work", type=Path, default=os.getenv("ZG_WORK"))
    parser.add_argument("--until", type=int, default=TOTAL)
    parser.add_argument("--output", type=Path, help="Optional local JSON path")
    parser.add_argument(
        "--local",
        action="store_true",
        help="Also fetch and verify every local Markdown response",
    )
    args = parser.parse_args()
    if not args.work or not args.config or not 1 <= args.until <= TOTAL:
        parser.error("Supply --work and --config with a valid --until")
    errors = Counter()
    examples = defaultdict(list)
    report = {"expected_articles": args.until}

    def error(label, example=None):
        errors[label] += 1
        if example is not None and len(examples[label]) < 20:
            examples[label].append(example)

    try:
        index = json.loads((args.work / "lab26-index.json").read_text())
        plan = list(timeline(Path(index["corpus"])))
        settings = yaml.safe_load(args.config.read_text())["spring"]
        verify_sql(settings, args.work, plan, args.until, report, error)
        verify_search(settings, args.work, args.until, report, error)
        verify_redis(settings, plan[: args.until], report, error)
        if args.local:
            verify_local(plan[: args.until], report, error)
    except (
        pymysql.Error,
        redis.RedisError,
        requests.RequestException,
        OSError,
        ValueError,
        RuntimeError,
        KeyError,
        yaml.YAMLError,
    ) as exc:
        error("audit execution failed", type(exc).__name__)
    report.update(ok=not errors, errors=dict(errors), examples=dict(examples))
    data = json.dumps(report, ensure_ascii=False, indent=2)
    if args.output:
        args.output.write_text(data + "\n", encoding="utf-8")
    print(data)
    return 1 if errors else 0


if __name__ == "__main__":
    raise SystemExit(main())
