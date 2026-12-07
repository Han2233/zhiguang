#!/usr/bin/env python3
"""Rebuild public/demo-community-v1 from a restored local community snapshot."""

import argparse
import fcntl
import hashlib
import os
import re
import tempfile
from contextlib import closing
from pathlib import Path

import pymysql


PUBLIC_ASSETS = """
    SELECT wanted.asset_key, asset.mime, asset.sha256, asset.payload
    FROM (
        SELECT CONCAT('avatars/', demo_accounts.account_key, '.png') AS asset_key
        FROM demo_accounts JOIN users ON users.id = demo_accounts.user_id
        UNION ALL
        SELECT CONCAT('posts/', demo_posts.slug, '/', files.filename)
        FROM demo_posts JOIN know_posts ON know_posts.id = demo_posts.post_id
        CROSS JOIN (SELECT 'content.md' AS filename UNION ALL SELECT 'cover.jpg') AS files
        WHERE know_posts.status = 'published' AND know_posts.visible = 'public'
    ) AS wanted
    LEFT JOIN demo_community_asset AS asset ON asset.asset_key = wanted.asset_key
    ORDER BY wanted.asset_key
"""
ASSET_KEY = re.compile(
    r"(?:avatars/[a-z0-9][a-z0-9-]{0,119}\.png|posts/[a-z0-9][a-z0-9-]{0,119}/(?:content\.md|cover\.jpg))"
)
MIME = {".md": "text/markdown", ".jpg": "image/jpeg", ".png": "image/png"}


def stage_assets(rows, directory):
    count = 0
    for key, mime, digest, data in rows:
        if not ASSET_KEY.fullmatch(key):
            raise ValueError("Invalid demo asset path")
        path = directory / key
        if (
            mime != MIME[path.suffix]
            or data is None
            or hashlib.sha256(data).hexdigest() != digest
        ):
            raise ValueError(
                f"Missing asset, incorrect type or SHA-256 mismatch: {key}"
            )
        path.parent.mkdir(parents=True, exist_ok=True)
        # Duplicate keys, including collisions on a case-insensitive volume, cannot overwrite one another.
        with path.open("xb") as target:
            target.write(data)
        count += 1
    return count


def restore(rows, public_dir):
    public_dir = public_dir.resolve()
    public_dir.mkdir(parents=True, exist_ok=True)
    mirror = public_dir / "demo-community-v1"
    # Keep the previous tree outside the web root, including when a post has become private.
    with tempfile.TemporaryDirectory(
        prefix=".zhiguang-assets-", dir=public_dir.parent
    ) as work:
        staged, previous = Path(work) / "new", Path(work) / "old"
        staged.mkdir()
        count = stage_assets(rows, staged)
        lock = os.open(public_dir, os.O_RDONLY)
        try:
            fcntl.flock(lock, fcntl.LOCK_EX)
            if mirror.is_symlink() or (mirror.exists() and not mirror.is_dir()):
                raise ValueError("Expected a directory at public/demo-community-v1")
            if mirror.exists():
                for old in mirror.rglob("*"):
                    if old.is_symlink() or (
                        not old.is_dir()
                        and not ASSET_KEY.fullmatch(old.relative_to(mirror).as_posix())
                    ):
                        raise ValueError(
                            "Existing demo mirror contains an unrecognized file or symlink"
                        )
                mirror.rename(previous)
            try:
                staged.rename(mirror)
            except OSError:
                if previous.exists():
                    previous.rename(mirror)
                raise
        finally:
            os.close(lock)
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--schema", required=True, help="Restored local MySQL schema")
    parser.add_argument(
        "--public-dir", type=Path, required=True, help="Frontend public directory"
    )
    parser.add_argument("--socket", default="/tmp/mysql.sock")
    parser.add_argument("--local-user", default="root")
    args = parser.parse_args()
    if not Path(args.socket).is_socket():
        parser.error("--socket must point to a local MySQL socket")
    with closing(
        pymysql.connect(
            unix_socket=args.socket,
            user=args.local_user,
            database=args.schema,
            charset="utf8mb4",
            cursorclass=pymysql.cursors.SSCursor,
        )
    ) as db:
        with db.cursor() as cursor:
            cursor.execute(PUBLIC_ASSETS)
            count = restore(cursor, args.public_dir)
    print(
        f"Restored {count} verified public assets to {args.public_dir / 'demo-community-v1'}"
    )


if __name__ == "__main__":
    main()
