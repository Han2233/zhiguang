"""Collect original Chinese travel diaries and reading notes by 三峡星河."""
import json
import re
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from urllib.robotparser import RobotFileParser
from xml.etree import ElementTree

from lxml import html

from build import HOME, clean, digest, reject

ROOT = "https://kangaroogao.com"
AGENT = "ZhiguangCorpus/1.0"
LICENSE = "CC BY-NC-SA 4.0"
CC_URL = "https://creativecommons.org/licenses/by-nc-sa/4.0/"


def fetch(url):
    with urlopen(Request(url, headers={"User-Agent": AGENT}), timeout=12) as response:
        if not response.url.startswith(ROOT + "/"):
            raise ValueError(f"Unexpected source redirect for {url}")
        return response.read(3_000_000)


def extract(url, data):
    page = html.fromstring(data)
    article = page.xpath('//*[@id="article-container"]')
    notice = page.find_class("post-copyright__notice")
    new_license = notice and notice[0].xpath(
        './/a[starts-with(@href, $license)]', license=CC_URL)
    title = page.xpath('string(//meta[@property="og:title"]/@content)').strip()
    tags = set(page.xpath('//meta[@property="article:tag"]/@content'))
    if not article or not new_license or "文摘" in tags or title in {"我喜欢的诗", "行程轨迹汇总"}:
        return
    if "游记" in tags:
        category = "个人游记"
    elif tags & {"读书笔记", "阅读"}:
        category = "读书笔记"
    elif "文艺" in tags:
        category = "文艺随笔"
    else:
        return
    node = article[0]
    if re.search(r"本文转载|转载自|未经授权|禁止转载|另行授权", node.text_content()):
        return
    for element in node.xpath('.//script|.//style|.//figure|.//picture|.//iframe|.//img|.//blockquote|.//audio|.//video|.//button'):
        element.drop_tree()
    for block in node.xpath('.//p|.//h2|.//h3|.//h4|.//li|.//tr'):
        prefix = "## " if block.tag.startswith("h") else ""
        block.text = "\n\n" + prefix + (block.text or "")
        block.tail = "\n" + (block.tail or "")
    body = node.text_content().strip()
    if len(body) < 450:
        return
    author = "三峡星河"
    changes = "提取已授权的原创正文，移除媒体、长引用与页面组件，隐去联系信息。"
    record = dict(id="kangaroogao:" + url.rstrip("/").rsplit("/", 1)[-1], url=url,
                  source="kangaroogao-diary", version=digest(body), author=author,
                  body=body, title=title, license=LICENSE, license_url=CC_URL,
                  license_evidence=url, category=category, kind="生活分享",
                  credits=[dict(author=author, url=url, license=LICENSE,
                                license_url=CC_URL, changes=changes)])
    checked = dict(record, group="life")
    clean(checked)
    if not reject(checked):
        return record


def main():
    policy = RobotFileParser()
    policy.parse(fetch(ROOT + "/robots.txt").decode().splitlines())
    sitemap = ROOT + "/sitemap.xml"
    if not policy.can_fetch(AGENT, sitemap):
        raise SystemExit("Sitemap cannot be fetched")
    urls = sorted({loc.text for loc in ElementTree.fromstring(fetch(sitemap)).findall(".//{*}loc")
                   if loc.text and re.fullmatch(re.escape(ROOT) + r"/posts/[\w-]+/", loc.text)})
    output = HOME / "input/social_diary.jsonl"
    if output.exists():
        raise SystemExit(f"Input already exists at {output}")
    rows = []
    for url in urls:
        if not policy.can_fetch(AGENT, url):
            continue
        time.sleep(1)
        try:
            record = extract(url, fetch(url))
        except HTTPError as err:
            if err.code in (403, 429):
                break
            if err.code == 404:
                continue
            raise
        if record:
            rows.append(record)
    if not rows:
        raise SystemExit(f"No eligible content out of {len(urls)} pages")
    data = "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows)
    if len(data.encode()) > 9_000_000:
        raise SystemExit("Diary collection would exceed 9 MB")
    output.write_text(data, encoding="utf-8")
    print(f"{len(rows)} articles → {output}")


if __name__ == "__main__":
    main()
