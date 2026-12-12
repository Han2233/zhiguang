"""Back up only the demo community, then restore and verify the snapshot locally.

Requires Python packages PyMySQL, PyYAML, requests, redis and Pillow, plus MySQL
8 client tools. An offline restore needs only the SQL archive and local MySQL.
"""

import argparse
import base64
import gzip
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import tempfile
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import datetime
from pathlib import Path
from urllib.parse import unquote_to_bytes, urlsplit

import pymysql
from pymysql.cursors import DictCursor


SOURCE_TABLES = ("users", "know_posts", "following", "follower", "demo_community_asset")
LOCAL_DDL = {
    "demo_accounts": "account_key VARCHAR(80) PRIMARY KEY, user_id BIGINT UNSIGNED NOT NULL UNIQUE",
    "demo_posts": "slug VARCHAR(120) PRIMARY KEY, post_id BIGINT UNSIGNED NOT NULL UNIQUE",
    "demo_interactions": """kind ENUM('follow','like','fav') NOT NULL, user_id BIGINT UNSIGNED NOT NULL,
            target_id BIGINT UNSIGNED NOT NULL, PRIMARY KEY(kind,user_id,target_id)""",
    "demo_media": """kind ENUM('body','cover','avatar') NOT NULL, owner_id BIGINT UNSIGNED NOT NULL,
            object_key VARCHAR(600) NOT NULL, source_url TEXT NOT NULL, byte_size INT UNSIGNED NOT NULL,
            sha256 CHAR(64) NOT NULL, media_type VARCHAR(80) NOT NULL,
            PRIMARY KEY(kind,owner_id)""",
}
TABLES = (*SOURCE_TABLES, *LOCAL_DDL)



def check(condition, message):
    if not condition:
        raise ValueError(message)


def fixture_rows(work):
    def load(name):
        return json.loads((work / (name + ".json")).read_text())

    accounts, state, plan = load("accounts"), load("state"), load("interactions")
    posts = state["posts"]
    from seed import PEOPLE, corpus

    articles = corpus()
    supported = [{post["slug"] for post in articles if post.get("batch") != "20261212"},
                 {post["slug"] for post in articles}]
    check(set(accounts) == set(PEOPLE) and set(posts) in supported,
          "Unexpected account or post manifest")
    user_ids = {k: int(v["id"]) for k, v in accounts.items()}
    post_ids = {k: int(v["id"]) for k, v in posts.items()}
    check(
        len(set(user_ids.values())) == len(accounts) and len(set(post_ids.values())) == len(posts),
        "Duplicate fixture IDs",
    )
    check(set(state["avatars"]) == set(user_ids), "Avatar checklist incomplete")
    interactions = []
    for kind in ("follow", "like", "fav"):
        pairs = plan[kind]
        markers = {a + "/" + b for a, b in pairs}
        applied = state["applied"][kind]
        check(
            len(pairs) == len(markers)
            and set(applied) == markers
            and all(v is True for v in applied.values()),
            f"{kind} actions and confirmed fixture state differ",
        )
        targets = user_ids if kind == "follow" else post_ids
        interactions.extend(
            dict(kind=kind, user_id=user_ids[a], target_id=targets[b]) for a, b in pairs
        )
    return accounts, state, user_ids, post_ids, interactions


def query(db, statement, params=()):
    with db.cursor() as cur:
        cur.execute(statement, params)
        return cur.fetchall()


def execute(db, statement, params=()):
    with db.cursor() as cur:
        cur.execute(statement, params)


def dataset_digest(rows):
    def normalize(value):
        if isinstance(value, bytes):
            return {"size": len(value), "sha256": hashlib.sha256(value).hexdigest()}
        return str(value)

    encoded = sorted(
        json.dumps(
            row,
            sort_keys=True,
            ensure_ascii=False,
            default=normalize,
            separators=(",", ":"),
        )
        for row in rows
    )
    return hashlib.sha256("\n".join(encoded).encode()).hexdigest()


def asset_ids(account_ids, post_ids):
    return [f"avatars/{key}.png" for key in account_ids] + [
        f"posts/{slug}/{file}"
        for slug in post_ids
        for file in ("content.md", "cover.jpg")
    ]


def cloud_rows(config, account_ids, post_ids):
    source = config["spring"]["datasource"]
    url = urlsplit(source["url"].removeprefix("jdbc:"))
    check(
        url.scheme == "mysql" and url.path == "/zhiguang",
        "Expected Zhiguang MySQL database",
    )
    args = dict(
        host=url.hostname,
        port=url.port or 3306,
        user=source["username"],
        password=source["password"],
        database=url.path[1:],
        charset="utf8mb4",
        cursorclass=DictCursor,
        connect_timeout=12,
        read_timeout=40,
    )
    with closing(pymysql.connect(**args)) as db:
        execute(db, "SET SESSION time_zone = '+00:00'")
        execute(db, "SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        execute(db, "START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
        tables = {}
        rows = {}
        for table in SOURCE_TABLES:
            if table in ("following", "follower"):
                where = "from_user_id IN %s AND to_user_id IN %s"
                params = (tuple(account_ids.values()), tuple(account_ids.values()))
            elif table == "demo_community_asset":
                where = "asset_key IN %s"
                params = (tuple(asset_ids(account_ids, post_ids)),)
            else:
                where = "id IN %s"
                params = (
                    tuple((account_ids if table == "users" else post_ids).values()),
                )
            rows[table] = list(
                query(db, f"SELECT * FROM `{table}` WHERE " + where, params)
            )
            tables[table] = query(db, f"SHOW CREATE TABLE `{table}`")[0]["Create Table"]
        db.rollback()
    return tables, rows


def verify_redis(config, user_ids, post_ids, edges):
    import redis

    cfg = config["spring"]["data"]["redis"]
    expected = {(e["kind"], e["user_id"], e["target_id"]) for e in edges}
    with redis.Redis(
        host=cfg["host"],
        port=cfg.get("port", 6379),
        password=cfg.get("password"),
        db=cfg.get("database", 0),
        socket_connect_timeout=10,
        socket_timeout=20,
    ) as client:
        checks = [
            (kind, uid, pid)
            for uid in user_ids.values()
            for pid in post_ids.values()
            for kind in ("like", "fav")
        ]
        pipe = client.pipeline(transaction=False)
        for kind, uid, pid in checks:
            pipe.getbit(f"bm:{kind}:knowpost:{pid}:{uid // 32768}", uid % 32768)
        for edge, found in zip(checks, pipe.execute(), strict=True):
            check(bool(found) == (edge in expected), f"Redis bitmap mismatch: {edge}")


def verify_follows(rows, edges):
    follows = {(e["user_id"], e["target_id"]) for e in edges if e["kind"] == "follow"}
    for name in ("following", "follower"):
        actual = {
            (r["from_user_id"], r["to_user_id"])
            for r in rows[name]
            if r["rel_status"] == 1
        }
        check(actual == follows, f"{name} projection differs from fixture follows")


def media_plan(rows, accounts, state, user_ids, post_ids):
    from seed import corpus

    users = {row["id"]: row for row in rows["users"]}
    posts = {row["id"]: row for row in rows["know_posts"]}
    check(
        set(users) == set(user_ids.values()) and set(posts) == set(post_ids.values()),
        "Missing cloud rows",
    )
    assets = {a["asset_key"]: a for a in rows["demo_community_asset"]}
    check(
        set(assets) == set(asset_ids(user_ids, post_ids)),
        "Missing or unexpected cloud asset",
    )
    specs = {s["slug"]: s for s in corpus() if s["slug"] in post_ids}
    check(set(specs) == set(post_ids), "Article slugs differ from fixture")
    plan = []

    def add(kind, owner, url, key, public):
        plan.append((kind, owner, url, assets[key], public))

    for name, uid in user_ids.items():
        row = users[uid]
        rec = accounts[name]
        check(
            row["email"] == rec["email"]
            and row["phone"] == rec["phone"]
            and row["zg_id"] == "zg_demo_" + name,
            f"Account identity mismatch: {name}",
        )
        check(
            row["avatar"] == state["avatars"][name], f"Avatar origin mismatch: {name}"
        )
        add("avatar", uid, row["avatar"], f"avatars/{name}.png", True)
    for slug, pid in post_ids.items():
        row = posts[pid]
        spec = specs[slug]
        rec = state["posts"][slug]
        public = spec.get("visibility", "public") == "public" and not spec.get("draft")
        check(
            row["creator_id"] == user_ids[spec["author"]]
            and row["title"] == spec["title"],
            f"Article identity mismatch: {slug}",
        )
        check(
            row["status"] == ("draft" if spec.get("draft") else "published")
            and row["visible"] == spec.get("visibility", "public"),
            f"Publication state mismatch: {slug}",
        )
        key = f"posts/{slug}/content.md"
        expected = spec["body"].encode()
        check(
            row["content_sha256"] == hashlib.sha256(expected).hexdigest()
            and row["content_size"] == len(expected)
            and expected == assets[key]["payload"],
            f"Body bytes, length or digest mismatch: {slug}",
        )
        check(
            row["content_object_key"] == key and rec.get("complete") is True,
            f"Incomplete post: {slug}",
        )
        add("body", pid, row["content_url"], key, public)
        covers = json.loads(row["img_urls"])
        check(
            isinstance(covers, list)
            and len(covers) == 1
            and isinstance(covers[0], str),
            f"Unexpected cover list: {slug}",
        )
        if public:
            check(covers[0] == rec["cover_url"], f"Unexpected public cover: {slug}")
        add("cover", pid, covers[0], f"posts/{slug}/cover.jpg", public)
    return plan


def verify_media(item):
    import requests
    from PIL import Image

    kind, owner, url, asset, public = item
    key, data = asset["asset_key"], asset["payload"]
    check(0 < len(data) <= 8 * 1024 * 1024, f"Invalid asset size: {key}")
    digest = hashlib.sha256(data).hexdigest()
    check(digest == asset["sha256"], f"Cloud asset digest mismatch: {key}")
    mime = {"body": "text/markdown", "cover": "image/jpeg", "avatar": "image/png"}[kind]
    check(asset["mime"].split(";")[0].strip() == mime, f"Wrong cloud media type: {key}")
    if public:
        check(
            url == "http://127.0.0.1:5173/demo-community-v1/" + key,
            f"Unexpected mirror URL: {key}",
        )
        try:
            with requests.get(
                url, timeout=(4, 20), allow_redirects=False, stream=True
            ) as response:
                check(
                    response.status_code == 200,
                    f"HTTP mirror {key} returned {response.status_code}",
                )
                pos = 0
                for block in response.iter_content(64 * 1024):
                    check(
                        data[pos : pos + len(block)] == block,
                        f"HTTP mirror differs from cloud BLOB: {key}",
                    )
                    pos += len(block)
                check(pos == len(data), f"HTTP mirror size mismatch: {key}")
        except requests.RequestException as exc:
            raise RuntimeError(f"HTTP mirror {key}: {type(exc).__name__}") from None
        reference = url
    else:
        header, sep, value = url.partition(",")
        fields = header.split(";")
        check(
            sep and fields[0] == "data:" + mime,
            f"Private media is not an inline {mime}: {key}",
        )
        inline = (
            base64.b64decode(value, validate=True)
            if "base64" in fields[1:]
            else unquote_to_bytes(value)
        )
        check(inline == data, f"Private data URI differs from cloud BLOB: {key}")
        reference = "embedded"
    if kind != "body":
        with Image.open(io.BytesIO(data)) as image:
            check(
                image.format == ("PNG" if kind == "avatar" else "JPEG"),
                f"Invalid image format: {key}",
            )
            image.verify()
    return dict(
        kind=kind,
        owner_id=owner,
        object_key=key,
        source_url=reference,
        byte_size=len(data),
        sha256=digest,
        media_type=mime,
    )


def new_schema(local, prefix):
    check(
        bool(re.fullmatch(r"zhiguang_demo_[a-z0-9_]{1,42}", prefix)),
        "Unexpected local schema prefix",
    )
    for i in range(1, 1000):
        name = prefix if i == 1 else f"{prefix}_{i:02}"
        try:
            execute(
                local,
                f"CREATE DATABASE `{name}` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci",
            )
        except pymysql.err.ProgrammingError as exc:
            if exc.args[0] != 1007:
                raise
        else:
            local.select_db(name)
            return name
    raise RuntimeError("No unused backup schema available")


def check_local(local):
    checks = {r["table_name"]: r for r in query(local, "SELECT * FROM demo_integrity")}
    check(set(checks) == set(TABLES), "Incomplete snapshot manifest")
    counts = {}
    for table in TABLES:
        data = query(local, f"SELECT * FROM `{table}`")
        check(
            len(data) == checks[table]["row_count"]
            and dataset_digest(data) == checks[table]["digest"],
            f"Local table verification failed: {table}",
        )
        counts[table] = len(data)
    bad = query(
        local,
        """SELECT COUNT(*) AS n FROM demo_media m LEFT JOIN demo_community_asset a
        ON m.object_key = a.asset_key WHERE a.asset_key IS NULL OR OCTET_LENGTH(a.payload) <> m.byte_size
        OR SHA2(a.payload,256) <> m.sha256 OR m.sha256 <> a.sha256""",
    )[0]["n"]
    expected_media = counts["demo_accounts"] + 2 * counts["demo_posts"]
    check(bad == 0 and counts["demo_media"] == counts["demo_community_asset"] == expected_media,
          "Media verification failed")
    return counts


def local_client(binary, args, *flags):
    return [
        binary,
        "--no-defaults",
        "--protocol=SOCKET",
        "--socket=" + args.socket,
        "--user=" + args.local_user,
        "--default-character-set=utf8mb4",
        *flags,
    ]


def dump(local, rows, schema, work, args):
    with local.cursor() as cur:
        for name in TABLES:
            data = rows[name]
            if data:
                columns = list(data[0])
                names = ",".join("`" + k + "`" for k in columns)
                values = ",".join(["%s"] * len(columns))
                cur.executemany(
                    f"INSERT INTO `{name}` ({names}) VALUES ({values})",
                    [tuple(row[k] for k in columns) for row in data],
                )
        cur.executemany(
            "INSERT INTO demo_integrity(table_name,row_count,digest) VALUES(%s,%s,%s)",
            [(name, len(rows[name]), dataset_digest(rows[name])) for name in TABLES],
        )
    local.commit()
    counts = check_local(local)
    path = work / (schema + ".sql.gz")
    check(not path.exists(), "Snapshot filename already exists")
    with tempfile.NamedTemporaryFile(
        dir=work, suffix=".sql.gz.tmp", delete=False
    ) as temp:
        temporary = Path(temp.name)
    try:
        with (
            gzip.open(temporary, "wb") as sink,
            subprocess.Popen(
                local_client(
                    "mysqldump",
                    args,
                    "--single-transaction",
                    "--hex-blob",
                    "--set-gtid-purged=OFF",
                    "--no-tablespaces",
                    "--column-statistics=0",
                    "--skip-add-drop-table",
                    schema,
                ),
                stdout=subprocess.PIPE,
            ) as proc,
        ):
            shutil.copyfileobj(proc.stdout, sink)
            check(proc.wait() == 0, "mysqldump failed")
        os.link(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)
    return path, counts


def restore(local, snapshot, args):
    target = new_schema(local, "zhiguang_demo_restore_" + datetime.now().strftime("%Y%m%d"))
    with (
        gzip.open(snapshot, "rb") as data,
        subprocess.Popen(
            local_client("mysql", args, "--binary-mode", target), stdin=subprocess.PIPE
        ) as proc,
    ):
        shutil.copyfileobj(data, proc.stdin)
        proc.stdin.close()
        check(proc.wait() == 0, "mysql restore failed")
    return target, check_local(local)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", type=Path)
    parser.add_argument("--config", type=Path)
    parser.add_argument(
        "--restore",
        type=Path,
        help="Restore a trusted snapshot from this script to a new local schema",
    )
    parser.add_argument("--socket", default="/tmp/mysql.sock")
    parser.add_argument("--local-user", default="root")
    args = parser.parse_args()
    os.umask(0o077)
    with closing(
        pymysql.connect(
            unix_socket=args.socket,
            user=args.local_user,
            charset="utf8mb4",
            binary_prefix=True,
            cursorclass=DictCursor,
            autocommit=True,
        )
    ) as local:
        execute(local, "SET SESSION time_zone = '+00:00'")
        if args.restore:
            name, totals = restore(local, args.restore, args)
            print(
                json.dumps(
                    dict(restored_schema=name, counts=totals),
                    ensure_ascii=False,
                    indent=2,
                )
            )
            return
        if not args.work or not args.config:
            parser.error("backup requires --work and --config")
        import yaml

        config = yaml.safe_load(args.config.read_text())
        accounts, state, uids, pids, edges = fixture_rows(args.work)
        ddl, rows = cloud_rows(config, uids, pids)
        verify_follows(rows, edges)
        plan = media_plan(rows, accounts, state, uids, pids)
        verify_redis(config, uids, pids, edges)
        rows["demo_accounts"] = [
            dict(account_key=k, user_id=v) for k, v in uids.items()
        ]
        rows["demo_posts"] = [dict(slug=k, post_id=v) for k, v in pids.items()]
        rows["demo_interactions"] = edges
        with ThreadPoolExecutor(max_workers=6) as pool:
            rows["demo_media"] = list(pool.map(verify_media, plan))
        name = new_schema(local, "zhiguang_demo_backup_" + datetime.now().strftime("%Y%m%d"))
        for table in SOURCE_TABLES:
            execute(local, ddl[table])
        for table, definition in LOCAL_DDL.items():
            execute(local, f"CREATE TABLE `{table}` ({definition}) ENGINE=InnoDB")
        execute(
            local,
            "CREATE TABLE demo_integrity(table_name VARCHAR(64) PRIMARY KEY,row_count INT UNSIGNED NOT NULL,digest CHAR(64) NOT NULL)",
        )
        local.begin()
        snapshot, totals = dump(local, rows, name, args.work, args)
        recovered, restored = restore(local, snapshot, args)
        check(restored == totals, "Row counts changed after restore")
        report = dict(
            created_at=datetime.now().astimezone().isoformat(),
            backup_schema=name,
            restored_schema=recovered,
            archive=snapshot.name,
            bytes=snapshot.stat().st_size,
            sha256=hashlib.sha256(snapshot.read_bytes()).hexdigest(),
            counts=totals,
            interactions={
                k: sum(e["kind"] == k for e in edges) for k in ("follow", "like", "fav")
            },
            media={
                k: sum(r["kind"] == k for r in rows["demo_media"])
                for k in ("body", "cover", "avatar")
            },
            cloud_checks="Scoped MySQL rows and BLOBs, Redis GETBIT matrix, public HTTP and private data URI byte equality",
            restore_checks="Full-row digests and every BLOB length/SHA-256 verified after restoring",
        )
        (args.work / (name + ".verified.json")).write_text(
            json.dumps(report, ensure_ascii=False, indent=2) + "\n"
        )
        print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
