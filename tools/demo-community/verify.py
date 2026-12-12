"""Verify the demo fixtures through their normal read paths after seeding and snapshotting."""

import argparse
import base64
import json
from collections import Counter
from contextlib import closing
from functools import partial
from pathlib import Path

import pymysql
import redis
import requests
import yaml

from backup import verify_redis
from seed import PEOPLE, api, cloud_db, corpus, graph, login, parallel


def require(condition, message):
    if not condition:
        raise ValueError(message)


def same_set(actual, expected, name):
    missing, extra = expected - actual, actual - expected
    require(
        not missing and not extra,
        f"{name}: missing {len(missing)} {sorted(missing)[:4]}, extra {len(extra)} {sorted(extra)[:4]}",
    )


def check_follows(config, accounts, planned):
    ids = {key: int(rec["id"]) for key, rec in accounts.items()}
    expected = {(ids[a], ids[b]) for a, b in planned}
    stats = {}
    with closing(cloud_db(config)) as db, db.cursor() as cursor:
        cursor.execute("START TRANSACTION READ ONLY")
        for table in ("following", "follower"):
            cursor.execute(
                f"SELECT from_user_id,to_user_id FROM {table} WHERE rel_status=1 "
                "AND (from_user_id IN %s OR to_user_id IN %s)",
                (tuple(ids.values()),) * 2,
            )
            rows = cursor.fetchall()
            same_set(set(rows), expected, table)
            require(
                len(rows) == len(expected), f"{table}: duplicate active relationship"
            )
            stats[table] = len(rows)
    return stats


def check_bitmaps(config, accounts, post_ids, graph_edges):
    users = {k: int(v["id"]) for k, v in accounts.items()}
    posts = {k: int(v) for k, v in post_ids.items()}
    expected = [
        dict(kind=kind, user_id=users[user], target_id=posts[slug])
        for kind in ("like", "fav")
        for user, slug in graph_edges[kind]
    ]
    verify_redis(yaml.safe_load(config.read_text()), users, posts, expected)
    return dict(
        comparisons=2 * len(posts) * len(users),
        set_bits=dict(Counter(edge["kind"] for edge in expected)),
    )


def check_counts(base, token, ids, edges):
    kinds = ("like", "fav")
    expected = {kind: Counter(slug for _, slug in edges[kind]) for kind in kinds}

    def read(slug):
        resp = api(
            base, f"counter/knowpost/{ids[slug]}", token, params={"metrics": "like,fav"}
        )
        counts = resp["counts"]
        for kind in kinds:
            require(
                counts[kind] == expected[kind][slug],
                f"{slug}/{kind}: got {counts[kind]}, expected {expected[kind][slug]}",
            )
        return counts

    counts = parallel(ids, read)
    return dict(articles=len(counts), **{k: sum(x[k] for x in counts) for k in kinds})


def check_feed(base, public_ids, hidden_ids):
    seen = set()
    for page in range(1, 501):
        result = api(base, "knowposts/feed", params={"page": page, "size": 7})
        ids = [str(p["id"]) for p in result["items"]]
        require(
            result["page"] == page and result["size"] == 7,
            f"Feed page metadata: {page}",
        )
        require(
            not seen.intersection(ids) and len(set(ids)) == len(ids),
            f"Duplicate IDs on feed page {page}",
        )
        seen.update(ids)
        require(
            not hidden_ids.intersection(seen), "Non-public fixture in the public feed"
        )
        if not result["hasMore"]:
            same_set(seen & public_ids, public_ids, "public feed fixtures")
            return dict(
                pages=page,
                public_fixtures=len(public_ids),
                other_articles=len(seen - public_ids),
            )
        require(ids, f"Feed page {page} is empty but reports more")
    raise ValueError("Feed did not reach its last page")


def read_detail(base, frontend, accounts, token, post, pid):
    slug = post["slug"]
    detail = api(base, f"knowposts/detail/{pid}", token)
    for field, want in {
        "id": pid,
        "authorId": accounts[post["author"]]["id"],
        "title": post["title"],
        "description": post["summary"],
        "tags": post["tags"],
        "visible": post.get("visibility", "public"),
    }.items():
        require(detail[field] == want, f"{slug}: {field} does not match")
    url = detail["contentUrl"]
    if detail["visible"] == "public":
        require(
            url == f"{frontend}/demo-community-v1/posts/{slug}/content.md",
            f"{slug}: public body URL",
        )
        resp = requests.get(url, timeout=(8, 25), allow_redirects=False)
        require(resp.status_code == 200, f"{slug}: public body HTTP {resp.status_code}")
        body = resp.content
    else:
        header, encoded = url.split(",", 1)
        require(header == "data:text/markdown;base64", f"{slug}: private body format")
        body = base64.b64decode(encoded, validate=True)
    require(body == post["body"].encode(), f"{slug}: body bytes differ from corpus")
    return len(body)


def check_access(base, frontend, accounts, tokens, hidden, ids):
    # Compare normal application roles using only the two designated synthetic records.
    denials = {}
    for p in hidden:
        slug = p["slug"]
        response = requests.get(
            f"{base}/api/v1/knowposts/detail/{ids[slug]}",
            headers={"Authorization": "Bearer " + tokens["xin"]},
            timeout=(8, 45),
            allow_redirects=False,
        )
        if response.status_code == 400:
            error = response.json()
            denied = (
                error.get("code") == "BAD_REQUEST"
                and error.get("message") == "无权限查看"
            )
        else:
            denied = response.status_code == 403
        require(
            denied,
            f"{slug}: expected an access denial, got HTTP {response.status_code}",
        )
        denials[slug] = response.status_code
    for p in hidden:
        read_detail(base, frontend, accounts, tokens[p["author"]], p, ids[p["slug"]])
    return dict(outsider_denials=denials, owner_bodies=len(hidden))


def check_public_bodies(base, frontend, accounts, posts, ids):
    def read(post):
        return read_detail(base, frontend, accounts, None, post, ids[post["slug"]])

    sizes = parallel(posts, read)
    return dict(articles=len(sizes), verified_bytes=sum(sizes))


SEARCHES = (
    (
        "Java",
        ["java-first-book-loan", "java-foundation-trace", "java-route-diagnostic"],
        None,
    ),
    ("早八早餐", ["pocket-breakfast", "canteen-early-eight"], None),
    ("中位数", ["queue-five-waits", "median-two-windows"], None),
    ("声音地图", ["forest-sound-walk", "sound-map-captions"], None),
    ("字幕", ["caption-pause-card", "sound-map-captions"], None),
    ("堤灯", ["coast-blue-hour"], None),
    ("承天寺", ["moon-courtyard-reading"], None),
    ("CSV", ["quoted-csv-notebook"], None),
    ("桃花源记", ["peach-spring-route"], None),
    ("HTTP", ["mdn-managed-caches"], "HTTP"),
    (
        "XMLHttpRequest",
        ["mdn-fetch-http-errors"],
        None,
    ),  # Present in the body, absent from the title.
)


def check_search(base, token, ids, hidden_ids, searches=SEARCHES):
    stats = {}
    for query, slugs, tag in searches:
        params = {"q": query, "size": 20}
        if tag:
            params["tags"] = tag
        seen, cursors = set(), set()
        while True:
            result = api(base, "search", token, params=params)
            page = result["items"]
            found = {str(row["id"]) for row in page}
            require(
                len(found) == len(page) and not seen.intersection(found),
                f"Duplicate search result: {query}",
            )
            if tag:
                require(
                    all(tag in (row.get("tags") or []) for row in page),
                    f"Search tag filter: {tag}",
                )
            seen.update(found)
            require(
                not seen.intersection(hidden_ids),
                f"Non-public fixture in search: {query}",
            )
            if not result["hasMore"]:
                break
            after = result.get("nextAfter")
            require(
                after and after not in cursors and len(cursors) < 300,
                f"Invalid search cursor: {query}",
            )
            cursors.add(after)
            params["after"] = after
        missing = [slug for slug in slugs if ids[slug] not in seen]
        require(not missing, f"{query}: expected article(s) missing {missing}")
        stats[query] = dict(
            hits=len(seen), expected_hits={slug: ids[slug] for slug in slugs}
        )
    return stats


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", required=True, type=Path)
    parser.add_argument("--work", required=True, type=Path)
    parser.add_argument("--base", required=True)
    parser.add_argument("--frontend", default="http://127.0.0.1:5173")
    parser.add_argument("--scope", choices=("all", "articles", "interactions"), default="all")
    args = parser.parse_args()
    base, frontend = args.base.rstrip("/"), args.frontend.rstrip("/")
    posts = corpus()
    public = [
        p
        for p in posts
        if p.get("visibility", "public") == "public" and not p.get("draft")
    ]
    hidden = [p for p in posts if p not in public]
    accounts = json.loads((args.work / "accounts.json").read_text())
    ids = {
        k: str(v["id"])
        for k, v in json.loads((args.work / "state.json").read_text())["posts"].items()
    }
    same_set(set(accounts), set(PEOPLE), "fixture accounts")
    same_set(set(ids), {p["slug"] for p in posts}, "fixture article IDs")
    require(
        len(set(ids.values())) == len(posts)
        and len({rec["id"] for rec in accounts.values()}) == len(PEOPLE),
        "Duplicate fixture identifiers",
    )
    edges = graph(posts)
    public_ids = {ids[p["slug"]] for p in public}
    hidden_ids = {ids[p["slug"]] for p in hidden}
    tokens = login(base, accounts)
    print(json.dumps({"password_logins": len(tokens)}), flush=True)
    failed = []
    stages = {
        "follows": lambda: check_follows(args.config, accounts, edges["follow"]),
        "redis": lambda: check_bitmaps(args.config, accounts, ids, edges),
        "counter_api": lambda: check_counts(base, tokens["xin"], ids, edges),
        "public_feed": lambda: check_feed(base, public_ids, hidden_ids),
        "private_access": lambda: check_access(
            base, frontend, accounts, tokens, hidden, ids
        ),
        "public_bodies": lambda: check_public_bodies(
            base, frontend, accounts, public, ids
        ),
    }
    for search in SEARCHES:
        stages["search/" + search[0]] = partial(
            check_search, base, tokens["xin"], ids, hidden_ids, (search,)
        )
    interaction_checks = {"follows", "redis", "counter_api"}
    for name, run in stages.items():
        if args.scope != "all" and (name in interaction_checks) != (args.scope == "interactions"):
            continue
        try:
            result = run()
        except (
            ValueError, RuntimeError, requests.RequestException, pymysql.MySQLError,
            redis.RedisError, KeyError,
        ) as exc:
            failed.append(name)
            result = {"error": str(exc)}
        print(json.dumps({name: result}, ensure_ascii=False), flush=True)
    for _, slugs, _ in SEARCHES:
        for slug in slugs:
            print(f"{slug} {frontend}/post/{ids[slug]}")
    if failed:
        raise SystemExit("Failed checks: " + ", ".join(failed))


if __name__ == "__main__":
    main()
