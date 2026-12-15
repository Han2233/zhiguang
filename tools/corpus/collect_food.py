"""Collect Chinese recipes from a pinned Unlicense HowToCook snapshot."""

import argparse
from collections import Counter
from contextlib import contextmanager
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import tarfile
from tempfile import NamedTemporaryFile
from urllib.parse import quote
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[2]
CORPUS = ROOT / ".local/corpus"
REPOSITORY = "Anduin2017/HowToCook"
REVISION = "d9766cbec47531dd500a3b4585a2d89115606c2e"
SOURCE = f"https://github.com/{REPOSITORY}/blob/{REVISION}"
IMAGE = re.compile(r"!\[[^\]\n]*\]\([^\n]*?\)(?:\{[^\n}]*\})?|<img\b[^>]*>", re.I)
LINK = re.compile(r"(?<!!)\[([^\]\n]+)\]\([^\n]*?\)")


@contextmanager
def temporary_path(destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=destination.parent, delete=False) as handle:
        scratch = Path(handle.name)
    try:
        yield scratch
        scratch.replace(destination)
    finally:
        scratch.unlink(missing_ok=True)


def download(destination):
    url = f"https://codeload.github.com/{REPOSITORY}/tar.gz/{REVISION}"
    with temporary_path(destination) as scratch:
        with urlopen(url, timeout=45) as response, scratch.open("wb") as output:
            shutil.copyfileobj(response, output)


def clean(body):
    body = IMAGE.sub("", body)
    body = LINK.sub(r"\1", body)
    body = re.sub(r"<!--.*?-->", "", body, flags=re.S)
    # Common contribution invitation, outside the recipe instructions.
    body = re.sub(r"^如果您遵循本指南的制作流程[^\n]*(?:\n|$)", "", body, flags=re.M)
    return re.sub(r"\n[ \t]*\n(?:[ \t]*\n)+", "\n\n", body).strip()


def iter_recipes(archive_path):
    with tarfile.open(archive_path, "r:gz") as archive:
        if archive.pax_headers.get("comment") != REVISION:
            raise ValueError("Unexpected Git revision in archive")
        members = sorted((m for m in archive if m.isfile()), key=lambda m: m.name)
        licenses = [m for m in members if PurePosixPath(m.name).parts[1:] == ("LICENSE",)]
        if len(licenses) != 1 or b"<https://unlicense.org>" not in archive.extractfile(licenses[0]).read():
            raise ValueError("Expected the upstream Unlicense")
        hashes = set()
        for member in members:
            path = PurePosixPath(member.name)
            parts = path.parts
            if len(parts) < 4 or parts[1] != "dishes" or parts[2] == "template":
                continue
            if path.suffix != ".md" or path.name.lower() == "readme.md" or member.size > 100_000:
                continue
            original = archive.extractfile(member).read().decode("utf-8-sig")
            heading = re.match(r"# (.+)\n", original.replace("\r\n", "\n").lstrip())
            if not heading:
                continue
            body = clean(original.replace("\r\n", "\n"))
            if not re.search(r"^##\s+操作", body, re.M) or len(re.findall(r"[\u4e00-\u9fff]", body)) < 75:
                continue
            digest = hashlib.sha256(body.encode("utf-8")).hexdigest()
            if digest in hashes:
                continue
            hashes.add(digest)
            relative = "/".join(parts[1:])
            yield {
                "id": "howtocook:" + relative,
                "title": heading.group(1).strip(),
                "body": body,
                "source": "howtocook",
                "url": SOURCE + "/" + quote(relative),
                "author": "HowToCook 贡献者",
                "license": "Unlicense",
                "license_url": SOURCE + "/LICENSE",
                "category": "美食烹饪",
                "kind": "菜谱分享",
                "date": "",
                "version": REVISION,
                "source_section": parts[2],
            }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", type=Path, default=CORPUS / "raw/food/recipes.tgz")
    parser.add_argument("--output", type=Path, default=CORPUS / "input/food.jsonl")
    args = parser.parse_args()
    if not args.archive.exists():
        download(args.archive)
    counts = Counter()
    with temporary_path(args.output) as scratch:
        with scratch.open("w", encoding="utf-8") as handle:
            for recipe in iter_recipes(args.archive):
                handle.write(json.dumps(recipe, ensure_ascii=False) + "\n")
                counts[recipe["source_section"]] += 1
        if not counts:
            raise ValueError("No recipes passed validation")
    print(f"{sum(counts.values())} recipes → {args.output}")
    print(dict(sorted(counts.items())))


if __name__ == "__main__":
    main()
