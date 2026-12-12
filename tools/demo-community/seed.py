"""Populate an explicitly selected Zhiguang test instance with repeatable community fixtures."""

import argparse
import base64
import concurrent.futures
import fcntl
import hashlib
import io
import json
import os
import random
import secrets
import threading
from contextlib import closing
from datetime import datetime, timedelta
from pathlib import Path
from urllib.parse import urlsplit

import bcrypt
import pymysql
import requests
import yaml
from PIL import Image, ImageDraw, ImageFont

HERE = Path(__file__).resolve().parent
PEOPLE = {
    "lin": ("林序", "后端", "从借书台这样的小项目开始讲 Java。"),
    "zhou": ("周末写代码", "前端", "关心搜索框、键盘和那些慢半拍的界面。"),
    "qiu": ("阿秋做实验", "数据", "喜欢把一个直觉变成可以复查的小实验。"),
    "mo": ("墨鱼同学", "学习", "把看不懂的题拆成能在纸上走一遍的步骤。"),
    "he": ("何工的笔记", "工程", "记录项目在真实限制下为什么这样选。"),
    "yu": ("余米的厨房", "饮食", "课表排得很满，依然想吃上一口热早餐。"),
    "lu": ("小陆看展", "摄影", "用手机拍校园，也爱去看安静的小展。"),
    "shan": ("山禾", "步行", "喜欢沿河散步和画步行路线。"),
    "tang": ("唐梨", "读书", "图书馆常客，一本书一般会读两遍。"),
    "wen": ("文小满", "校园", "把试过的校园生活小办法写下来。"),
    "bei": ("贝壳在路上", "校园", "刚开始在知光逛，喜欢收藏周末路线。"),
    "chen": ("陈皮汽水", "前端", "业余写前端，遇见好例子就点个赞。"),
    "dao": ("稻草星球", "饮食", "宿舍里研究简单的饭，周五晚逛书店。"),
    "nan": ("南窗", "读书", "在通勤路上读长文。"),
    "ji": ("季风同学", "后端", "关注从零学 Java 的经验。"),
    "mei": ("梅子留白", "摄影", "拍照后对比不同光线下的样片。"),
    "peng": ("一支蓝铅笔", "学习", "跨学科读者，一半时间读技术、一半时间读生活。"),
    "xin": ("刚到的栗子", "校园", "刚加入知光，准备寻找第一批关注。"),
}
AUTHORS = list(PEOPLE)[:10]
WRITE_LOCK = threading.RLock()


def write_json(path, data):
    with WRITE_LOCK:
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n")
        os.replace(tmp, path)


def cloud_db(config):
    settings = yaml.safe_load(Path(config).read_text())["spring"]["datasource"]
    url = urlsplit(settings["url"].removeprefix("jdbc:"))
    if url.path != "/zhiguang":
        raise ValueError("Select the Zhiguang test database explicitly")
    return pymysql.connect(
        host=url.hostname,
        port=url.port or 3306,
        user=settings["username"],
        password=settings["password"],
        database=url.path[1:],
        charset="utf8mb4",
        connect_timeout=12,
        read_timeout=50,
        write_timeout=50,
    )


def ensure_asset_table(db):
    with db.cursor() as cur:
        cur.execute(
            "CREATE TABLE IF NOT EXISTS demo_community_asset (asset_key VARCHAR(180) PRIMARY KEY, mime VARCHAR(80) NOT NULL, sha256 CHAR(64) NOT NULL, payload MEDIUMBLOB NOT NULL) ENGINE=InnoDB"
        )
    db.commit()


def store_asset(cur, args, key, mime, data, public):
    sha = hashlib.sha256(data).hexdigest()
    cur.execute(
        "INSERT INTO demo_community_asset (asset_key,mime,sha256,payload) VALUES (%s,%s,%s,%s) ON DUPLICATE KEY UPDATE mime=VALUES(mime),sha256=VALUES(sha256),payload=VALUES(payload)",
        (key, mime, sha, data),
    )
    if not public:
        return "data:" + mime + ";base64," + base64.b64encode(data).decode()
    local_file = args.public_dir / "demo-community-v1" / key
    local_file.parent.mkdir(parents=True, exist_ok=True)
    local_file.write_bytes(data)
    return args.frontend.rstrip("/") + "/demo-community-v1/" + key


def account_rows(work, config):
    file = work / "accounts.json"
    if not file.exists():
        records = {}
        for i, key in enumerate(PEOPLE):
            records[key] = dict(
                email=f"{key}@community.example.test",
                phone=f"1000026{i + 1:04d}",
                password="Zg!" + secrets.token_urlsafe(17),
            )
        write_json(file, records)
    records = json.loads(file.read_text())
    with closing(cloud_db(config)) as db, db.cursor() as cur:
        for i, (key, (name, tag, bio)) in enumerate(PEOPLE.items()):
            rec = records[key]
            cur.execute(
                "SELECT id,phone,email,zg_id,password_hash FROM users WHERE email=%s OR phone=%s OR zg_id=%s",
                (rec["email"], rec["phone"], "zg_demo_" + key),
            )
            rows = cur.fetchall()
            if rows:
                if (
                    len(rows) != 1
                    or rows[0][1:4] != (rec["phone"], rec["email"], "zg_demo_" + key)
                    or not bcrypt.checkpw(rec["password"].encode(), rows[0][4].encode())
                ):
                    raise RuntimeError("Existing non-fixture identity: " + key)
                uid = rows[0][0]
            else:
                password_hash = bcrypt.hashpw(
                    rec["password"].encode(), bcrypt.gensalt(rounds=12)
                ).decode()
                created = datetime.now() - timedelta(
                    days=0 if key == "xin" else 28 + (i * 7) % 42
                )
                cur.execute(
                    "INSERT INTO users (email,phone,password_hash,nickname,zg_id,bio,tags_json,created_at) VALUES (%s,%s,%s,%s,%s,%s,%s,%s)",
                    (
                        rec["email"],
                        rec["phone"],
                        password_hash,
                        name,
                        "zg_demo_" + key,
                        bio,
                        json.dumps([tag], ensure_ascii=False),
                        created,
                    ),
                )
                uid = cur.lastrowid
            rec["id"] = str(uid)
        db.commit()
    write_json(file, records)
    return records


def api(base, path, token=None, method="GET", **kwargs):
    headers = {"Authorization": "Bearer " + token} if token else {}
    response = requests.request(
        method, base + "/api/v1/" + path, headers=headers, timeout=60, **kwargs
    )
    if not response.ok:
        raise RuntimeError(
            f"{method} {path.split('?')[0]} returned {response.status_code}: {response.text[:160]}"
        )
    return response.json() if response.content else None


def parallel(items, action, workers=4):
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        return list(pool.map(action, items))


def login(base, records):
    def one(key):
        rec = records[key]
        data = api(
            base,
            "auth/login",
            method="POST",
            json=dict(
                identifierType="EMAIL",
                identifier=rec["email"],
                password=rec["password"],
            ),
        )
        if str(data["user"]["id"]) != rec["id"]:
            raise RuntimeError("Login user mismatch: " + key)
        return key, data["token"]["accessToken"]

    return dict(parallel(records, one))


def avatar(key):
    color = ["#39566b", "#805649", "#536742", "#91674a", "#57466b", "#466a64"][
        list(PEOPLE).index(key) % 6
    ]
    im = Image.new("RGB", (128, 128), color)
    draw = ImageDraw.Draw(im)
    fonts = [
        Path("/System/Library/Fonts/STHeiti Medium.ttc"),
        Path("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc"),
    ]
    fontfile = next((p for p in fonts if p.exists()), None)
    label = PEOPLE[key][0][0] if fontfile else key[:2].upper()
    font = (
        ImageFont.truetype(str(fontfile), 66)
        if fontfile
        else ImageFont.load_default(size=45)
    )
    draw.text((64, 64), label, anchor="mm", font=font, fill="#fff4da")
    out = io.BytesIO()
    im.save(out, format="PNG")
    return out.getvalue()


def corpus():
    posts = []
    for name in ("engineering", "campus", "engineering-web", "campus-web"):
        posts.extend(json.loads((HERE / "content" / f"{name}.json").read_text()))
    if len(posts) != 30 or len({p["slug"] for p in posts}) != 30:
        raise ValueError("Expected 30 distinct public articles")
    random.Random(1207).shuffle(posts)
    for slug, author, title, text, draft in [
        (
            "private-field-note",
            "lin",
            "内部试读：借书台的草图",
            "下一次读书会的私人备忘。讨论借书状态何时写回，先请组员画出两个状态。",
            False,
        ),
        (
            "unreleased-walk",
            "wen",
            "未发布：雨后的西门路线",
            "沿西门走到图书馆需要实地计时，准备补一张自绘地图后再发布。",
            True,
        ),
    ]:
        posts.append(
            dict(
                slug=slug,
                author=author,
                title=title,
                summary=text[:32],
                body="## 手记\n\n" + text,
                tags=["手记"],
                visibility="private",
                draft=draft,
            )
        )
    expansion = json.loads((HERE / "content" / "expansion.json").read_text())
    existing = {post["slug"] for post in posts}
    if len(expansion) != 20 or len(existing | {post["slug"] for post in expansion}) != len(posts) + len(expansion):
        raise ValueError("Invalid expansion article count or duplicate slug")
    # Spread new posts around the earlier edition while retaining the original article timestamps.
    hours_before_anchor = (0, 17, 42, 70, 102, 145, 209, 254, 325, 349,
                           377, 402, 431, 464, 493, 525, 554, 587, 615, 647)
    for article, hours in zip(expansion, hours_before_anchor, strict=True):
        article["batch"] = "20261212"
        article["hours_before_anchor"] = hours
    return posts + expansion


def publish(args, rec, token, p, state, save, ordinal):
    from covers import render_cover

    base = args.base.rstrip("/")
    key = p["slug"]
    if state.get("complete"):
        return state["id"]
    if "id" not in state:
        if state.get("creating"):
            raise RuntimeError("Confirm the pending draft ID before retrying: " + key)
        state["creating"] = True
        save()
        state["id"] = str(api(base, "knowposts/drafts", token, "POST")["id"])
        state.pop("creating")
        save()
    pid = state["id"]
    uid = rec["id"]
    public = p.get("visibility", "public") == "public"
    body = p["body"].encode()
    asset_key = "posts/" + key + "/content.md"
    route = "knowposts/" + pid
    with closing(cloud_db(args.config)) as db, db.cursor() as cur:
        cur.execute(
            "SELECT status FROM know_posts WHERE id=%s AND creator_id=%s", (pid, uid)
        )
        row = cur.fetchone()
        if not row or row[0] not in ("draft", "published"):
            raise RuntimeError("Fixture draft missing: " + key)
        body_url = store_asset(cur, args, asset_key, "text/markdown", body, public)
        cover_url = store_asset(
            cur,
            args,
            "posts/" + key + "/cover.jpg",
            "image/jpeg",
            render_cover(p),
            public,
        )
        cur.execute(
            "UPDATE know_posts SET content_url=%s, content_object_key=%s, content_size=%s, content_sha256=%s WHERE id=%s AND creator_id=%s",
            (
                body_url,
                asset_key,
                len(body),
                hashlib.sha256(body).hexdigest(),
                pid,
                uid,
            ),
        )
        db.commit()
        meta = {
            "title": p["title"],
            "description": p["summary"],
            "tags": p["tags"],
            "imgUrls": [cover_url],
            "visible": p.get("visibility", "public"),
        }
        api(base, route, token, "PATCH", json=meta)
        if not p.get("draft") and row[0] == "draft":
            api(base, route + "/publish", token, "POST")
        # Backdate only fixtures. A subsequent metadata event lets ES see the final timeline.
        published_at = datetime.fromisoformat(args.anchor) - timedelta(
            hours=5 + ordinal * 17, minutes=ordinal * 3
        )
        if p.get("batch") == "20261212":
            published_at = datetime.fromisoformat(args.expansion_anchor) - timedelta(
                hours=p["hours_before_anchor"]
            )
        cur.execute(
            "UPDATE know_posts SET create_time=%s,publish_time=%s WHERE id=%s AND creator_id=%s",
            (
                published_at - timedelta(hours=2),
                None if p.get("draft") else published_at,
                pid,
                uid,
            ),
        )
        if cur.rowcount and not p.get("draft"):
            cur.execute(
                "SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() "
                "AND table_name='know_post_feed_versions'"
            )
            if cur.fetchone():
                cur.execute(
                    "INSERT INTO know_post_feed_versions (scope_key,revision) VALUES (%s,1),('public',1) "
                    "ON DUPLICATE KEY UPDATE revision=revision+1",
                    ("mine:" + str(uid),),
                )
        db.commit()
        api(base, route, token, "PATCH", json=meta)
        state.update(complete=True, cover_url=cover_url if public else None)
        save()
    return pid


def graph(posts):
    rng = random.Random(5089)
    users = list(PEOPLE)[:-1]
    public = [p for p in posts if p.get("visibility", "public") == "public"]
    additions = [p for p in public if p.get("batch") == "20261212"]
    public = [p for p in public if p.get("batch") != "20261212"]
    follows, likes, favs = [], [], []

    def side(key):
        return key in AUTHORS[:5] + ["chen", "ji", "peng"]

    for i, key in enumerate(users):
        choices = [k for k in users if k != key]

        def follow_score(k):
            return rng.random() + 0.55 * (side(k) == side(key)) + 0.45 * (k in AUTHORS)

        choices.sort(key=follow_score, reverse=True)
        followed = choices[: 3 + i % 5]
        follows.extend([key, k] for k in followed)
        eligible = [
            p for p in public if p["author"] != key and p["slug"] != "endpaper-map"
        ]

        def interest(p):
            return (
                rng.random()
                + 0.46 * (side(p["author"]) == side(key))
                + 0.35 * (p["author"] in followed)
                + 0.5 * (p["slug"] == "java-first-book-loan")
            )

        eligible.sort(key=interest, reverse=True)
        liked = eligible[: 5 + i % 6]
        likes.extend([key, p["slug"]] for p in liked)
        saved = rng.sample(liked, 2 + i % 3) + [eligible[len(liked) + 1]]
        favs.extend([key, p["slug"]] for p in saved)
    # A separate random stream keeps every previously published user-to-post edge stable.
    for index, p in enumerate(additions):
        rng = random.Random("community-20261212/" + p["slug"])
        readers = [name for name in users if name != p["author"]]
        rng.shuffle(readers)
        liked = readers[: 3 + index % 4]
        saved = liked[: 1 + index % 2] + [readers[len(liked)]]
        likes.extend([reader, p["slug"]] for reader in liked)
        favs.extend([reader, p["slug"]] for reader in saved)
    return dict(follow=follows, like=likes, fav=favs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=["accounts", "posts", "interactions"])
    parser.add_argument("--config", required=True)
    parser.add_argument("--work", required=True, type=Path)
    parser.add_argument("--base", required=True)
    parser.add_argument("--public-dir", required=True, type=Path)
    parser.add_argument("--frontend", default="http://127.0.0.1:5173")
    parser.add_argument("--anchor", default="2026-12-07T18:00:00")
    parser.add_argument("--expansion-anchor", default="2026-12-12T18:00:00")
    args = parser.parse_args()
    os.umask(0o077)
    args.work.mkdir(parents=True, exist_ok=True)
    lock = (args.work / ".seed.lock").open("a")
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    base = args.base.rstrip("/")
    records = (
        account_rows(args.work, args.config)
        if args.phase == "accounts"
        else json.loads((args.work / "accounts.json").read_text())
    )
    tokens = login(base, records)
    state_path = args.work / "state.json"
    state = (
        json.loads(state_path.read_text())
        if state_path.exists()
        else {"avatars": {}, "posts": {}, "applied": {}}
    )

    def save():
        write_json(state_path, state)

    if args.phase == "accounts":
        with closing(cloud_db(args.config)) as db, db.cursor() as cur:
            ensure_asset_table(db)
            for key, rec in records.items():
                url = store_asset(
                    cur, args, "avatars/" + key + ".png", "image/png", avatar(key), True
                )
                cur.execute(
                    "UPDATE users SET avatar=%s WHERE id=%s AND zg_id=%s",
                    (url, rec["id"], "zg_demo_" + key),
                )
                state["avatars"][key] = url
            db.commit()
        save()
        print("Password login and avatars confirmed:", len(records), flush=True)
        return
    posts = corpus()
    if args.phase == "posts":
        for p in posts:
            state["posts"].setdefault(p["slug"], {})

        def publish_one(item):
            ordinal, p = item
            pid = publish(
                args,
                records[p["author"]],
                tokens[p["author"]],
                p,
                state["posts"][p["slug"]],
                save,
                ordinal,
            )
            print("Post ready", p["slug"], pid, flush=True)

        parallel(enumerate(posts), publish_one)
        return
    edges = graph(posts)
    write_json(args.work / "interactions.json", edges)
    for kind, pairs in edges.items():
        done = state["applied"].setdefault(kind, {})

        def apply_one(pair):
            key, target = pair
            marker = key + "/" + target
            if marker in done:
                return
            if kind == "follow":
                api(
                    base,
                    "relation/follow",
                    tokens[key],
                    "POST",
                    params={"toUserId": records[target]["id"]},
                )
            else:
                result = api(
                    base,
                    "action/" + kind,
                    tokens[key],
                    "POST",
                    json={
                        "entityType": "knowpost",
                        "entityId": state["posts"][target]["id"],
                    },
                )
                if result.get("liked" if kind == "like" else "faved") is not True:
                    raise RuntimeError("Interaction inactive: " + kind + " " + marker)
            done[marker] = True
            save()

        parallel(pairs, apply_one)
        print(kind, len(done), flush=True)


if __name__ == "__main__":
    main()
