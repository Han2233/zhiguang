"""Seed deterministic interactions for the lab26 community import."""

import hashlib
import random
import re
import time
from datetime import UTC, datetime

# Keys are on the single Redis instance used by the Zhiguang test backend.
# Leave existing bits alone and fold only successful transitions into both counters.
REACTIONS = """
local fresh = redis.call('HEXISTS',KEYS[1],ARGV[1]) == 0
redis.call('SET',KEYS[2],string.rep(string.char(0),20),'NX')
redis.call('SET',KEYS[3],string.rep(string.char(0),20),'NX')
local likes, favs = 0, 0
if fresh then
    for n=4,#KEYS do
        if redis.call('SETBIT',KEYS[n],ARGV[n-1],1) == 0 then
            if n < tonumber(ARGV[2]) then likes = likes+1 else favs = favs+1 end
        end
    end
    redis.call('BITFIELD',KEYS[2],'INCRBY','u32',32,likes,'INCRBY','u32',64,favs)
    redis.call('BITFIELD',KEYS[3],'INCRBY','u32',64,1,
        'INCRBY','u32',96,likes,'INCRBY','u32',128,favs)
    redis.call('HSET',KEYS[1],ARGV[1],1)
end
return redis.call('BITFIELD',KEYS[2],'GET','u32',32,'GET','u32',64)
"""


def fingerprint(*parts):
    return hashlib.sha256("|".join(map(str, parts)).encode()).hexdigest()


def follow_pairs(users, seed):
    edges = set()
    for user in users:
        rng = random.Random(fingerprint(seed, "follow", user))
        if rng.random() < 0.22:
            continue
        candidates = [peer for peer in users if peer != user]
        for peer in rng.sample(candidates, min(len(candidates), rng.randint(2, 11))):
            edges.add((user, peer))
            if rng.random() < 0.21:
                edges.add((peer, user))
    return sorted(edges)


def seed_relations(cursor, cache, users, seed):
    edges = follow_pairs(users, seed)
    # Match the app projection lock. The transaction stays open until Redis sees the snapshot.
    cursor.execute("SHOW TABLES LIKE 'relation_projection_lock'")
    if cursor.fetchone():
        cursor.executemany(
            "INSERT INTO relation_projection_lock(user_id) VALUES (%s) "
            "ON DUPLICATE KEY UPDATE user_id=VALUES(user_id)",
            [(user,) for user in users],
        )
    rows = [
        (int(fingerprint(seed, "edge", source, target)[:15], 16), source, target)
        for source, target in edges
    ]
    now = datetime.now()
    cursor.executemany(
        "INSERT INTO following (id,from_user_id,to_user_id,rel_status,created_at,updated_at) "
        "VALUES (%s,%s,%s,%s,%s,%s) ON DUPLICATE KEY UPDATE id=following.id",
        [(*row, 1, now, now) for row in rows],
    )
    # Following is authoritative. Copy its status for missing mirror rows.
    for offset in range(0, len(rows), 1000):
        batch = rows[offset : offset + 1000]
        slots = ",".join(["(%s,%s,%s)"] * len(batch))
        cursor.execute(
            "INSERT INTO follower (id,from_user_id,to_user_id,rel_status,created_at,updated_at) "
            "SELECT id,from_user_id,to_user_id,rel_status,created_at,updated_at FROM following "
            f"WHERE (id,from_user_id,to_user_id) IN ({slots}) ON DUPLICATE KEY UPDATE id=follower.id",
            tuple(value for row in batch for value in row),
        )
    counts = []
    for table, column in (("following", "from_user_id"), ("follower", "to_user_id")):
        slots = ",".join(["%s"] * len(users))
        cursor.execute(
            f"SELECT {column} AS user_id, COUNT(*) AS count FROM {table} "
            f"WHERE rel_status=1 AND {column} IN ({slots}) GROUP BY {column}",
            users,
        )
        counts.append({row["user_id"]: row["count"] for row in cursor.fetchall()})
    with cache.pipeline(transaction=False) as pipe:
        for user in users:
            key = f"ucnt:{user}"
            pipe.set(key, bytes(20), nx=True)
            pipe.execute_command(
                "BITFIELD",
                key,
                "SET",
                "u32",
                0,
                counts[0].get(user, 0),
                "SET",
                "u32",
                32,
                counts[1].get(user, 0),
            )
            pipe.delete(f"uf:flws:{user}", f"uf:fans:{user}")
        pipe.execute()
    return len(edges)


def activity_plan(posts, users, seed):
    for post in posts:
        pid, author = post["id"], post["user_id"]
        rng = random.Random(fingerprint(seed, "post", pid))
        readers = [user for user in users if user != author]
        if not readers or rng.random() < (
            0.58 if post.get("kind") == "百科条目" else 0.31
        ):
            yield post, [], [], False, False
            continue
        count = min(len(readers), 36, 1 + int(rng.paretovariate(1.65)))
        likes = rng.sample(readers, count)
        favs = rng.sample(
            readers, min(len(readers), max(0, int(count * rng.uniform(0.1, 0.65))))
        )
        comment = rng.random() < 0.084
        yield post, likes, favs, comment, comment and rng.random() < 0.48


def own_posts(cursor, users, posts):
    slots = ",".join(["%s"] * len(users))
    cursor.execute(
        f"SELECT id FROM users WHERE id IN ({slots}) AND zg_id REGEXP '^lab26[0-9]{{6}}$'",
        users,
    )
    if {row["id"] for row in cursor.fetchall()} != set(users):
        raise ValueError("Activity users must belong to lab26")
    if not posts:
        return
    requested = {p["id"]: p["user_id"] for p in posts}
    if len(requested) != len(posts) or set(requested.values()) - set(users):
        raise ValueError("Duplicate post or author outside the cohort")
    slots = ",".join(["%s"] * len(requested))
    cursor.execute(
        f"SELECT id,creator_id FROM know_posts WHERE id IN ({slots}) AND `status`='published' "
        "AND visible='public' AND content_object_key REGEXP '^posts/lab26-[0-9]+/content[.]md$'",
        tuple(requested),
    )
    if {row["id"]: row["creator_id"] for row in cursor.fetchall()} != requested:
        raise ValueError(
            "Activity posts must be public lab26 imports with matching authors"
        )


PROMPTS = [
    ("咖啡|饮食|烘焙|做饭|菜谱", "这里提到的做法，你觉得哪一步最影响成品？"),
    ("宠物|陪伴", "第一次接触这类宠物，日常照料有什么容易忽略的地方？"),
    ("家居|装修|收纳", "如果空间比较小，有哪些办法可以优先尝试？"),
    ("运动|户外", "刚开始接触这项活动，选装备时最应该看什么？"),
    ("亲子", "第一次带孩子尝试这个活动，哪些准备可以提前做？"),
    ("数码|摄影", "想进一步了解实际使用感受，有什么细节值得留意？"),
    ("文化|展览|游记|出行", "如果第一次来，有哪些细节值得特别留意？"),
]


def write_comments(cursor, threads, seed):
    roots = []
    replies = []
    now = time.time_ns() // 1_000_000
    for post, reader, reply in threads:
        pid, author = post["id"], post["user_id"]
        source = post.get("publish_time")
        if isinstance(source, str):
            source = datetime.fromisoformat(source)
        stamp = (
            int(source.replace(tzinfo=source.tzinfo or UTC).timestamp() * 1000)
            if source
            else now
        )
        created = min(now - 1, stamp + 180_000 + pid % 86_400_000)
        title = " ".join(post["title"].split())[:85].replace("@", "＠")
        category = str(post.get("category") or "")
        question = next(
            (prompt for pattern, prompt in PROMPTS if re.search(pattern, category)),
            "这篇里哪些细节可以作为入门的起点？",
        )
        root_key = fingerprint(seed, "root", pid)[:32]
        roots.append((pid, reader, root_key, f"读了《{title}》。{question}", created))
        if reply:
            replies.append(
                (
                    pid,
                    reader,
                    root_key,
                    author,
                    fingerprint(seed, "reply", pid)[:32],
                    f"可以先从《{title}》正文开头的介绍看起，再按自己的情况挑一节细读。",
                    min(now, created + 3_600_000),
                )
            )
    cursor.executemany(
        "INSERT INTO knowpost_comment (post_id,author_id,request_id,body,created_at_ms) "
        "VALUES (%s,%s,%s,%s,%s) ON DUPLICATE KEY UPDATE id=knowpost_comment.id",
        roots,
    )
    inserted = cursor.rowcount if roots else 0
    if replies:
        columns = (
            "post_id",
            "reader_id",
            "root_request",
            "author_id",
            "request_id",
            "body",
            "created_at_ms",
        )
        fields = ",".join("%s AS " + name for name in columns)
        relation = " UNION ALL ".join(f"SELECT {fields}" for _ in replies)
        cursor.execute(
            "INSERT INTO knowpost_comment (post_id,root_id,parent_id,author_id,request_id,body,created_at_ms) "
            "SELECT root.post_id,root.id,root.id,r.author_id,r.request_id,r.body,r.created_at_ms "
            f"FROM ({relation}) r JOIN knowpost_comment root "
            "ON root.post_id=r.post_id AND root.author_id=r.reader_id AND root.request_id=r.root_request "
            "WHERE root.deleted_at_ms IS NULL ON DUPLICATE KEY UPDATE id=knowpost_comment.id",
            tuple(value for row in replies for value in row),
        )
        inserted += cursor.rowcount
    return inserted


def seed_activity(
    db, redis, users, posts, *, seed="zg-scale-20261216", seed_follows=True
):
    """Commit activity in a dedicated MySQL connection after the import committed its rows.

    Use DictCursor and a redis-py connection to the site's single-instance Redis. Keep
    the cohort and seed fixed on retry. Update input posts with Redis counter snapshots.
    """
    users = sorted(set(map(int, users)))
    if not users:
        raise ValueError("Missing lab26 cohort")
    plan = list(activity_plan(posts, users, seed))
    report = {
        "follows": 0,
        "comments_inserted": 0,
        "like": 0,
        "fav": 0,
        "comments_available": True,
    }
    try:
        with db.cursor() as cursor:
            own_posts(cursor, users, posts)
            if seed_follows:
                report["follows"] = seed_relations(cursor, redis, users, seed)
            threads = [
                (p, likes[0], reply) for p, likes, _, comment, reply in plan if comment
            ]
            if threads:
                cursor.execute("SHOW TABLES LIKE 'knowpost_comment'")
                report["comments_available"] = bool(cursor.fetchone())
                if report["comments_available"]:
                    report["comments_inserted"] = write_comments(cursor, threads, seed)
        db.commit()
    except Exception:
        db.rollback()
        raise
    script = redis.register_script(REACTIONS)
    with redis.pipeline(transaction=False) as pipe:
        for post, likes, favs, _, _ in plan:
            pid, author = post["id"], post["user_id"]
            keys = [
                f"lab26:reactions:{fingerprint(seed)[:16]}",
                f"cnt:v1:knowpost:{pid}",
                f"ucnt:{author}",
            ]
            offsets = []
            for kind, actors in (("like", likes), ("fav", favs)):
                for user in actors:
                    chunk, bit = divmod(user, 32768)
                    keys.append(f"bm:{kind}:knowpost:{pid}:{chunk}")
                    offsets.append(bit)
            script(keys=keys, args=[pid, 4 + len(likes), *offsets], client=pipe)
        results = pipe.execute()
    for (post, *_), (like_count, favorite_count) in zip(plan, results, strict=True):
        post["like_count"] = like_count
        post["favorite_count"] = favorite_count
        report["like"] += like_count
        report["fav"] += favorite_count
    return report
