"""Build local JSONL of full travel guides from the Chinese Wikivoyage dump.

Install mwparserfromhell, then run python3 tools/corpus/collect_travel.py.
The cached dump can also be supplied with --dump.
"""

import argparse
import bz2
import json
import re
import tempfile
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path
from urllib.parse import quote

import mwparserfromhell

ROOT = Path(__file__).resolve().parents[2]
LOCAL = ROOT / ".local/corpus"
DUMP_URL = (
    "https://dumps.wikimedia.org/zhwikivoyage/latest/"
    "zhwikivoyage-latest-pages-articles.xml.bz2"
)
LICENSE_URL = "https://creativecommons.org/licenses/by-sa/4.0/"
LISTING_NAMES = {
    "see", "do", "buy", "eat", "drink", "sleep", "listing", "vcard",
    "marker", "go", "destination", "景点", "活动", "饮食", "住宿", "購物", "购物",
}
LISTING_FIELDS = ("name", "alt", "address", "directions", "hours", "price", "content")


def fetch_dump(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    request = urllib.request.Request(
        DUMP_URL, headers={"User-Agent": "ZhiguangLocalCorpus/1.0 (offline research fixture)"}
    )
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as temporary:
        partial = Path(temporary.name)
        try:
            with urllib.request.urlopen(request, timeout=45) as response:
                while block := response.read(1024 * 1024):
                    temporary.write(block)
            partial.replace(path)
        finally:
            partial.unlink(missing_ok=True)


def render(markup):
    markup = re.sub(r"(?ms)^\s*\{\|.*?^\s*\|\}", "", markup)
    markup = re.sub(r"<!--.*?-->", "", markup, flags=re.S)
    document = mwparserfromhell.parse(markup)
    for node in list(document.nodes):
        if isinstance(node, mwparserfromhell.nodes.Template):
            name = str(node.name).strip().replace("_", " ").lower()
            parts = []
            if name in LISTING_NAMES:
                for field in LISTING_FIELDS:
                    if node.has(field):
                        value = render(str(node.get(field).value))
                        if value:
                            parts.append(value)
            elif name in {"lang", "nowrap", "ruby", "typo"}:
                if node.params:
                    parts.append(render(str(node.params[-1 if name == "lang" else 0].value)))
            document.replace(node, " · ".join(parts))
        elif isinstance(node, mwparserfromhell.nodes.Heading):
            title = render(str(node.title))
            document.replace(node, f"\nZgHeading{node.level} {title}\n" if title else "")
        elif isinstance(node, mwparserfromhell.nodes.Wikilink):
            target = str(node.title).strip()
            prefix = target.lstrip(":").partition(":")[0].lower()
            if prefix in {"file", "image", "category", "文件", "檔案", "图像", "分類", "分类"}:
                document.remove(node)
            else:
                document.replace(node, render(str(node.text or node.title)))
        elif isinstance(node, mwparserfromhell.nodes.Tag):
            tag = str(node.tag).strip().lower()
            if tag in {"ref", "references", "gallery", "mapframe", "maplink", "math", "imagemap"}:
                document.remove(node)
    text = document.strip_code(normalize=True, collapse=False)
    text = re.sub(r"(?m)^ZgHeading([1-6]) ", lambda m: "#" * int(m.group(1)) + " ", text)
    text = re.sub(r"(?ms)^[ \t]*\{\|.*?^[ \t]*\|\}", "", text)
    text = re.sub(r"__\w+__", "", text)
    text = re.sub(r"-\{([^{}]+)\}-", lambda m: variant(m.group(1)), text)
    text = re.sub(r"\n[ \t]+\n", "\n\n", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def variant(text):
    fields = dict(
        (item.split(":", 1) for item in text.split(";") if ":" in item)
    )
    for key in ("zh-cn", "zh-hans", "zh", "zh-hant", "zh-tw"):
        if key in fields:
            return fields[key]
    return text if not fields else next(iter(fields.values()))


def articles(path, min_chars):
    with bz2.open(path, "rb") as stream:
        root = None
        for event, element in ET.iterparse(stream, events=("start", "end")):
            if root is None:
                root = element
            if event != "end" or element.tag.rsplit("}", 1)[-1] != "page":
                continue
            if element.findtext("{*}ns") == "0" and element.find("{*}redirect") is None:
                row = article(element, min_chars)
                if row:
                    yield row
            root.clear()


def article(page, min_chars):
    title = page.findtext("{*}title", "")
    revision = page.find("{*}revision")
    if revision is None or "/" in title or not title:
        return None
    page_id = page.findtext("{*}id")
    rev_id = revision.findtext("{*}id")
    source_text = revision.findtext("{*}text", "")
    if len(source_text) < min_chars or source_text.lstrip().lower().startswith("#redirect"):
        return None
    body = render(source_text)
    if len(body) < min_chars or len(re.findall(r"[\u3400-\u9fff]", body)) < len(body) * 0.25:
        return None
    url = f"https://zh.wikivoyage.org/wiki/{quote(title.replace(' ', '_'), safe='')}"
    history = f"https://zh.wikivoyage.org/w/index.php?curid={page_id}&action=history"
    return {
        "id": f"zhwikivoyage:{page_id}",
        "title": title,
        "body": body,
        "source": "zhwikivoyage",
        "url": url,
        "author": "中文维基导游贡献者",
        "license": "CC BY-SA 4.0",
        "license_url": LICENSE_URL,
        "category": "旅行出行",
        "kind": "旅行指南",
        "date": revision.findtext("{*}timestamp", ""),
        "version": rev_id,
        "credits": [{
            "author": "中文维基导游贡献者",
            "url": history,
            "license": "CC BY-SA 4.0",
            "license_url": LICENSE_URL,
            "revision_url": f"https://zh.wikivoyage.org/w/index.php?oldid={rev_id}",
            "changes": "从维基文本提取正文并转换为 Markdown。移除图片、地图、表格及导航模板。",
        }],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dump", type=Path, default=LOCAL / "raw/travel/dump.xml.bz2")
    parser.add_argument("--output", type=Path, default=LOCAL / "input/travel.jsonl")
    parser.add_argument("--min-chars", type=int, default=2500)
    parser.add_argument("--limit", type=int, default=400)
    args = parser.parse_args()
    if args.limit < 1 or args.min_chars < 1:
        parser.error("Provide positive values for --limit and --min-chars")
    if not args.dump.exists():
        fetch_dump(args.dump)
    rows = sorted(
        articles(args.dump, args.min_chars),
        key=lambda row: (-len(row["body"]), row["id"]),
    )[:args.limit]
    if not rows:
        parser.error("No article met the selection criteria")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(
        mode="w", encoding="utf-8", dir=args.output.parent, delete=False,
    ) as destination:
        temporary = Path(destination.name)
        try:
            for row in rows:
                destination.write(json.dumps(row, ensure_ascii=False) + "\n")
            destination.flush()
            temporary.replace(args.output)
        finally:
            temporary.unlink(missing_ok=True)
    print(f"{len(rows)} travel guides exported to {args.output}")


if __name__ == "__main__":
    main()
