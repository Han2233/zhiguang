"""Collect licensed personal essays from a pinned Chinese blog snapshot."""
import argparse
import io
import json
from pathlib import Path
import re
import tarfile
from urllib.parse import quote
from urllib.request import Request, urlopen

from build import clean as validate_body, reject, units
from collect_life import BASE, LICENSE_URL, clean

REPO = "pseudoyu/yu-blog"
REVISION = "2b68d1b11638f4d5c8ad32a77478e9d70396f8f4"
SITE = "https://www.pseudoyu.com/zh/"
PREFIX = "content/zh/posts/ideas/"
CACHE = BASE / "raw/extra_life"
USER_AGENT = {"User-Agent": "ZhiguangCorpus/1.0"}
MAX_ARCHIVE_BYTES = 10_000_000
MAX_UNITS = 1_200_000


def fetch(url, limit):
    with urlopen(Request(url, headers=USER_AGENT), timeout=30) as response:
        return response.read(limit)


def pinned_texts(package):
    files = {}
    with tarfile.open(fileobj=package, mode="r|gz") as archive:
        for member in archive:
            name = member.name.partition("/")[2]
            # The Chinese Ideas section is contiguous and sorted before the Tools section.
            if name.startswith("content/zh/posts/tools/"):
                break
            if member.isfile() and name.startswith(PREFIX) and name.endswith(".md"):
                if member.size > 300_000:
                    raise ValueError("Unexpectedly large Markdown article")
                files[name] = archive.extractfile(member).read().decode("utf-8")
    if not files:
        raise ValueError("Pinned snapshot contains no Chinese Ideas articles")
    return files


def load(archive_path):
    CACHE.mkdir(parents=True, exist_ok=True)
    notice_path = CACHE / "yu-license.html"
    if not notice_path.exists():
        notice_path.write_bytes(fetch(SITE, 250_000))
    if LICENSE_URL not in notice_path.read_text(encoding="utf-8") or "CC BY-NC-SA 4.0" not in notice_path.read_text(encoding="utf-8"):
        raise ValueError("The website licence requires rechecking")
    cache = CACHE / (REVISION + ".json")
    if cache.exists():
        return json.loads(cache.read_text(encoding="utf-8"))
    if archive_path:
        if archive_path.stat().st_size > MAX_ARCHIVE_BYTES:
            raise ValueError("Archive exceeds the configured budget")
        with archive_path.open("rb") as package:
            files = pinned_texts(package)
    else:
        url = f"https://codeload.github.com/{REPO}/tar.gz/{REVISION}"
        files = pinned_texts(io.BytesIO(fetch(url, MAX_ARCHIVE_BYTES)))
    cache.write_text(json.dumps(files, ensure_ascii=False), encoding="utf-8")
    return files


def records(files):
    for name, raw in files.items():
        parsed = re.match(r"\A---\n(.*?)\n---\n(.*)", raw, re.S)
        if not parsed:
            continue
        front, body = parsed.groups()
        title = re.search(r"(?m)^title:\s*(.+?)\s*$", front)
        date = re.search(r"(?m)^date:\s*(\d{4}-\d{2}-\d{2})", front)
        if not title or not date or not re.search(r"(?m)^draft:\s*false\s*$", front):
            continue
        if not re.search(r'(?m)^authors:\s*\n-\s*["\x27]?pseudoyu["\x27]?\s*$', front):
            continue
        if re.search("转载自|轉載自|禁止转载|禁止轉載|谢绝转载|未經許可|未经许可|来稿|CC BY", raw, re.I):
            continue
        # Remove Markdown block quotations and resource shortcodes. Keep original prose.
        body = clean(re.sub(r"(?m)^\s*>[^\n]*$", "", body))
        han = len(re.findall("[一-鿿]", body))
        if han < max(150, len(body) * 0.40) or not re.search("我|我们|这周|這週", body):
            continue
        title_text = title[1].strip(" \"'")
        category = "日常随笔"
        if re.search("读书|阅读|书单|书影音|书评", title_text):
            category = "阅读书评"
        elif re.search("音乐|演唱会|电影|剧场", title_text):
            category = "影视观后"
        elif re.search("旅行|日本|东京|京都|成都|北京|上海|香港", title_text):
            category = "个人游记"
        yield {
            "id": f"blog:{REPO}:{name}", "title": title_text, "body": body,
            "date": date[1], "source": "pseudoyu", "author": "pseudoyu",
            "url": f"https://github.com/{REPO}/blob/{REVISION}/{quote(name)}",
            "version": REVISION, "license": "CC BY-NC-SA 4.0",
            "license_url": LICENSE_URL, "license_evidence": SITE,
            "changes": "移除页面元数据、外链标记、图像、引用和嵌入模板。",
            "category": category, "kind": "生活分享"
        }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", type=Path, help="Already downloaded prefix of the pinned archive")
    options = parser.parse_args()
    rows = []
    count_units = 0
    known = {json.loads(line)["body"] for line in (BASE / "input/life.jsonl").read_text(encoding="utf-8").splitlines()}
    for row in records(load(options.archive)):
        validated = dict(row, group="life")
        validate_body(validated)
        if validated["body"] in known or reject(validated):
            continue
        row["body"] = validated["body"]
        count_units += units(row["body"])
        if count_units > MAX_UNITS:
            break
        rows.append(row)
        known.add(row["body"])
    if not rows:
        raise ValueError("No validated personal essays")
    dest = BASE / "input/extra_life.jsonl"
    temp = dest.with_suffix(".tmp")
    temp.write_text("".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows), encoding="utf-8")
    temp.replace(dest)
    print(f"{len(rows)} personal essays, {count_units:,} UTF-16 units")


if __name__ == "__main__":
    main()
