"""Collect licensed culture and lifestyle articles from the public Global Voices API.

Requires lxml. The API is read-only. Limit requests to the site's crawl delay, and
keep attribution linked to each article rather than requesting private user data.
"""
import argparse
from collections import Counter
from hashlib import sha256
from html import unescape
import json
import os
from pathlib import Path
import re
from tempfile import NamedTemporaryFile
from time import sleep
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, urlopen

from lxml import html

from build import HOME, clean, reject


SITE = "https://zht.globalvoices.org"
LICENSE = "CC BY 3.0"
LICENSE_URL = "https://creativecommons.org/licenses/by/3.0/"
TOPICS = {
    254: "咖啡与饮食文化", 252: "影视与纪实", 270: "摄影与数码",
    269: "音乐与舞蹈", 267: "阅读与文学", 278: "运动户外",
    239: "展览与城市生活", 247: "校园与职场", 261: "生活趣闻",
    317: "语言与文化", 250: "自然与环保", 282: "青年生活",
}
EXCLUDED = (281, 248, 245, 256, 227, 409, 417, 259)
UNSUITABLE_TITLE = re.compile(
    r"槍擊|槍殺|虐待|暴力|侵害|霸凌|色情|血腥|謀殺|殺人|勒索|黑手黨|武器|酒駕|軍事|行刑|犯罪|意外身亡|"
    r"戰爭|战争|政變|政变|總統|总统|總理|大選|大选|選舉|选举|元首|議會|议会|"
    r"抗爭|抗争|恐怖攻擊|恐怖攻击|謀殺|谋杀|強姦|强奸|性侵|自殺|自杀|砍殺|砍杀|"
    r"爆炸|鎮壓|镇压|疫情|大屠殺|大屠杀|核武|槍手|枪手|兒童色情|儿童色情|"
    r"抗議|抗议|示威|地緣政治|地缘政治|難民營|难民营|外交關係|外交关系"
)
EXTERNAL_RIGHTS = re.compile(
    r"(?m)^[^\n]*(?:本文|本篇|這篇文章|原文).{0,35}(?:授權轉載|经授权转载|經授權轉載|"
    r"獲授權轉載|获授权转载|版權所有|copyright|保留所有權利|all rights reserved)",
    re.IGNORECASE,
)
BYLINE = re.compile(r"^(?:(?:原文)?作者|撰文|撰稿|文字|翻譯|譯者|譯寫)\s*[:：]")
MEDIA = (
    ".//script|.//style|.//figure|.//figcaption|.//iframe|.//embed|.//object|.//table|"
    ".//blockquote|.//video|.//audio|.//img|.//aside|.//footer|"
    ".//*[contains(@class, 'wp-caption') or contains(@class, 'wp-block-embed') "
    "or contains(@class, 'wp-block-image') or contains(@class, 'gallery')]"
)


def convert(post):
    title = " ".join(unescape(post["title"]["rendered"]).split())
    url = post["link"]
    if UNSUITABLE_TITLE.search(title) or urlsplit(url).hostname != urlsplit(SITE).hostname:
        return None
    category = next((label for topic, label in TOPICS.items() if topic in post["categories"]), None)
    if not category or post["content"].get("protected", False):
        return None
    root = html.fragment_fromstring(post["content"]["rendered"], create_parent="div")
    if EXTERNAL_RIGHTS.search(root.text_content()):
        return None
    for element in root.xpath(MEDIA):
        element.drop_tree()

    paragraphs, bylines = [], []
    for element in root.xpath(".//p|.//li[not(.//p)]|.//h2|.//h3|.//h4|.//h5"):
        paragraph = " ".join(element.text_content().split())
        if not paragraph:
            continue
        if len(paragraph) <= 120 and BYLINE.match(paragraph):
            bylines.append(paragraph)
        else:
            paragraphs.append(("## " if element.tag.startswith("h") else "") + paragraph)
    body = "\n\n".join(paragraphs)
    if len(body) < 450 or len(re.findall("[一-鿿]", body)) < 230:
        return None
    author = " ／ ".join(dict.fromkeys(bylines)) if bylines else f"全球之聲繁體中文 · 作者 #{post['author']}"
    record = {
        "id": f"gvzh:{post['id']}", "title": title, "body": body, "url": url,
        "source": "globalvoices-zh", "author": author, "published": post["date"][:10],
        "category": category, "kind": "文化故事", "license": LICENSE, "license_url": LICENSE_URL,
        "version": f"{post['modified']}:{sha256(body.encode()).hexdigest()}",
        "credits": [{
            "author": author, "url": url, "license": LICENSE, "license_url": LICENSE_URL,
            "changes": "由公开页面提取繁体正文，移除图像、媒体、外部引文和联系方式。完整作者、译者及其他署名见原文。",
        }],
    }
    checked = dict(record, group="life")
    clean(checked)
    if reject(checked):
        return None
    record["body"] = checked["body"]
    return record


def request_page(page):
    query = urlencode({
        "categories": ",".join(map(str, TOPICS)),
        "categories_exclude": ",".join(map(str, EXCLUDED)),
        "per_page": 100,
        "orderby": "id",
        "order": "desc",
        "page": page,
        "_fields": "id,link,title,author,modified,date,content,categories",
    })
    request = Request(f"{SITE}/wp-json/wp/v2/posts?{query}", headers={
        "User-Agent": "ZhiguangCorpus/1.0 (offline reading research)",
    })
    with urlopen(request, timeout=30) as response:
        return json.load(response), int(response.headers["X-WP-TotalPages"])


def save(output, records):
    output.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=output.parent, delete=False) as temporary:
        path = Path(temporary.name)
        try:
            temporary.writelines(records)
            temporary.close()
            os.replace(path, output)
        finally:
            path.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=HOME / "input" / "social_voices.jsonl")
    parser.add_argument("--max-pages", type=int, default=15)
    parser.add_argument("--max-bytes", type=int, default=3_900_000,
                        help="Bound the output and its temporary copy to under 9 MB.")
    args = parser.parse_args()
    lines, seen, counts, dates = [], set(), Counter(), []
    total_bytes = 0
    for page in range(1, args.max_pages + 1):
        if page > 1:
            sleep(10)
        result, available = request_page(page)
        full = False
        for post in result:
            record = convert(post)
            if not record or record["id"] in seen:
                continue
            line = (json.dumps(record, ensure_ascii=False) + "\n").encode()
            if total_bytes + len(line) > args.max_bytes:
                full = True
                break
            total_bytes += len(line)
            lines.append(line)
            seen.add(record["id"])
            counts[record["category"]] += 1
            dates.append(record["published"])
        if lines:
            save(args.output, lines)
        print(f"Page {page}/{available}: {len(lines)} articles, {total_bytes:,} bytes", flush=True)
        if page >= available or full:
            break
    if not lines:
        raise ValueError("No eligible Global Voices articles")
    print(f"Published {min(dates)} to {max(dates)}: {dict(counts)}")


if __name__ == "__main__":
    main()
