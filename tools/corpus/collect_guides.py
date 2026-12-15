"""Long chapters from a pinned everyday guide. Optional, hash-locked MDN pilot."""
import argparse
import base64
import csv
import hashlib
import json
from pathlib import Path
import re
import tarfile
import time
from urllib.parse import quote
from urllib.request import urlopen, Request

ROOT = Path(__file__).resolve().parents[2]
BASE = ROOT / ".local/corpus"
REV = "2e42ee1ff7cc41a76794dea07e78f6efb6226cc4"
REPO = "eternity4719/HowToLiveBetter"
LINK = "https://github.com/" + REPO + "/blob/" + REV + "/"
PILOT = ROOT / "docs/ai-community/scale-pilot/mdn-pilot.csv"


def chapters():
    path = BASE / "raw/life/HowToLiveBetter.tgz"
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        url = "https://codeload.github.com/" + REPO + "/tar.gz/" + REV
        with urlopen(url, timeout=60) as stream:
            data = stream.read(12_000_000)
        if len(data) >= 12_000_000:
            raise ValueError("Unexpected archive size")
        path.write_bytes(data)
    with tarfile.open(path) as archive:
        if archive.pax_headers.get("comment") != REV:
            raise ValueError("Unexpected guide revision")
        prefix = "HowToLiveBetter-" + REV + "/"
        notice = archive.extractfile(prefix + "README.md").read().decode()
        if "CC BY 4.0" not in notice or "book/" not in notice:
            raise ValueError("Expected CC BY 4.0 grant for book/")
        for entry in archive:
            name = entry.name.removeprefix(prefix)
            if not re.match(r"book/(03|04|05|07|10|12|15|18|19|21|22|23|30|31|32)-.*\.md$", name):
                continue
            raw = archive.extractfile(entry).read().decode()
            text = re.sub(r"<!--.*?-->", "", raw, flags=re.S)
            text = re.sub(r"\[← 回总目录\]\(.*?\)", "", text)
            title = re.search(r"(?m)^# \d+\. (.+)$", text)[1]
            yield {
                "id": "life-guide:" + name, "title": title,
                "body": re.sub(r"\n{3,}", "\n\n", text).strip(),
                "author": "eternity4719 / HowToLiveBetter", "version": REV, "source": "life-guide",
                "license": "CC BY 4.0", "license_url": LINK + "LICENSE",
                "license_evidence": LINK + "README.md", "url": LINK + quote(name),
                "category": "生活决策", "kind": "生活指南", "date": "",
                "changes": "按原章节提取，移除目录导航与非显示注释。仅作检索材料，未核实各项建议。",
            }


def mdn():
    folder = BASE / "raw/mdn"
    folder.mkdir(parents=True, exist_ok=True)
    with PILOT.open(encoding="utf-8") as fh:
        for row in csv.DictReader(fh):
            sha = row["git_blob_sha1"]
            path = folder / (sha + ".md")
            if path.exists():
                payload = path.read_bytes()
            else:
                request = Request("https://api.github.com/repos/mdn/translated-content/git/blobs/" + sha,
                                  headers={"User-Agent": "ZhiguangCorpus/1.0"})
                with urlopen(request, timeout=30) as stream:
                    payload = base64.b64decode(json.load(stream)["content"])
                time.sleep(1)
            if hashlib.sha1(b"blob %d\0" % len(payload) + payload).hexdigest() != sha:
                raise ValueError("Unexpected MDN article contents")
            text = payload.decode().replace("\r\n", "\n").split("\n---\n", 1)[1].strip()
            if hashlib.sha256(text.encode()).hexdigest() != row["normalized_sha256"]:
                raise ValueError("Pilot drift")
            if not path.exists():
                path.write_bytes(payload)
            # Replace MDN macros with their first text argument, drop UI-only widgets.
            text = re.sub(r"\{\{(?:EmbedLiveSample|InteractiveExample|Previous(?:Next)?|Compat|Specifications).*?\}\}",
                          "", text, flags=re.I)
            text = re.sub(r'''\{\{[^{}]*?\(\s*["']([^'"]+)["'][^{}]*?\}\}''', r"\1", text)
            text = re.sub(r"\{\{[^{}\n]*\}\}", "", text)
            text = re.sub(r"!\[[^\]\n]*\]\([^\n)]*\)", "", text)
            yield {
                "id": "mdn:" + row["mdn_translated_content_path"], "title": row["title"],
                "body": text.strip(), "source": "mdn-zh", "url": row["source"], "author": row["credit"],
                "date": "", "version": sha, "license": "CC BY-SA 2.5 or later (text)",
                "license_url": row["license_info"], "category": "Web 开发", "kind": "技术文档",
                "changes": "去除元数据和网页控件。代码示例适用来源页单列许可。",
            }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mdn", action="store_true", help="Use the optional 36 pinned pilot documents")
    args = parser.parse_args()
    (BASE / "input").mkdir(parents=True, exist_ok=True)
    for name, rows in [("guides", chapters())] + ([("mdn", mdn())] if args.mdn else []):
        dest = BASE / "input" / (name + ".jsonl")
        out = [json.dumps(r, ensure_ascii=False) + "\n" for r in rows]
        if not out:
            raise ValueError("No rows")
        tmp = dest.with_suffix(".tmp")
        tmp.write_text("".join(out), encoding="utf-8")
        tmp.replace(dest)
        print(name, len(out))
