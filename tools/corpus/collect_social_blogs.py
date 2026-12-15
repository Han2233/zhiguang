"""Collect original lifestyle essays listed in Taxodium's public index."""
import json
import re
import time
from html import unescape
from html.parser import HTMLParser
from urllib.parse import urljoin
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from build import HOME, clean, digest, reject

SITE = "https://taxodium.ink/"
LICENSE = "https://creativecommons.org/licenses/by-nc-sa/4.0/"
LYRICS = re.compile(r"歌[词詞]|lyric|訳詞", re.I)
CACHE = HOME / "raw/social_blogs"
OUTPUT = HOME / "input/social_blogs.jsonl"
TOPICS = {"album": "音乐听感", "nichijou": "日常随笔", "travel": "个人游记", "book-and-movie": "阅读观影"}
DROP = {"blockquote", "figure", "script", "style", "pre", "audio", "video", "iframe", "table", "q"}
VOID = {"img", "br", "hr", "input", "source", "wbr", "meta", "link", "embed", "area", "track"}
BLOCK = {"p", "div", "li", "section", "br", "h1", "h2", "h3", "h4", "h5"}


class ArticleText(HTMLParser):
    def __init__(self):
        super().__init__()
        self.stack = []
        self.parts = []

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        hidden = (tag in DROP or attrs.get("id") in {"footnotes", "table-of-contents"}
                  or bool({"footnote", "verse", "org-src-container", "quote", "anchor"} & set(attrs.get("class", "").split())))
        hidden = hidden or bool(self.stack and self.stack[-1][1])
        if not hidden and tag in BLOCK:
            self.parts.append("\n")
        if tag not in VOID:
            self.stack.append((tag, hidden))

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)
        if tag not in VOID:
            self.handle_endtag(tag)

    def handle_endtag(self, tag):
        for i in range(len(self.stack) - 1, -1, -1):
            if self.stack[i][0] == tag:
                hidden = self.stack[i][1]
                del self.stack[i:]
                if not hidden and tag in BLOCK:
                    self.parts.append("\n")
                break

    def handle_data(self, data):
        if not self.stack or not self.stack[-1][1]:
            self.parts.append(re.sub(r"\s+", " ", data))


def get(url):
    with urlopen(Request(url, headers={"User-Agent": "ZhiguangCorpus/1.0 (local research)"}),
                 timeout=12) as response:
        data = response.read(600001)
        if len(data) > 600000:
            raise ValueError("Page exceeds source size limit")
        return data.decode("utf-8")


def article(url, topic):
    page = get(url)
    if LICENSE not in page or "所有原创內容均遵循" not in page:
        return
    match = re.search(r'<h1 class="title p-name">(.*?)</h1>(.*?)(?=<div id="postamble")', page, re.S)
    if not match:
        return
    header, html = match.groups()
    subtitle = re.search(r'<p class="subtitle"[^>]*>(.*?)</p>', html, re.S)
    if subtitle:
        header += " · " + subtitle[1]
    title = unescape(re.sub(r"<[^>]+>", "", header)).strip()
    if re.search(r"书摘|書摘|歌词|歌詞|轉載|转载|翻譯|翻译", title):
        return
    reader = ArticleText()
    reader.feed(html)
    body = re.sub(r"(?:\n[ \t]*){3,}", "\n\n", "".join(reader.parts)).strip()
    body = re.sub(r"(?:歌詞|歌词|引文)[「『“][^」』”]*[」』”]", "〔引文已略〕", body)
    if len(body) < 220 or len(re.findall(r"[\u4e00-\u9fff]", body)) < 200:
        return
    if re.search(r"(?:转载自|轉載自|原文作者[：:]|版权所有|版權所有|家庭住址|身份证号)", body):
        return
    row = dict(id="blog:taxodium:" + url.removeprefix(SITE), title=title, body=body,
               kind="生活分享", category=topic, source="taxodium", author="Spike Leung",
               version=digest(page), url=url, license="CC BY-NC-SA 4.0", license_url=LICENSE,
               license_evidence=url, changes="提取原创文章文字，清除引用、媒体、脚注、页面组件与可识别的联系方式。")
    check = dict(row, group="life")
    clean(check)
    if not reject(check):
        return dict(row, body=check["body"])


def flyburg():
    for slug, topic in (("iphone-13-pro", "数码体验"), ("japan-trip", "个人游记")):
        url = f"https://flyburg.cc/posts/{slug}/"
        cache = CACHE / (digest(url) + ".json")
        if cache.exists():
            yield json.loads(cache.read_text("utf-8"))
            continue
        time.sleep(.8)
        page = get(url)
        if LICENSE not in page or "许可协议" not in page:
            continue
        title = re.search(r"<title>([^<]+) - 羽城的博客</title>", page)
        content = re.search(r'markdown-content onload-animation">(.*?)</div>\s*<script', page, re.S)
        if not title or not content:
            continue
        reader = ArticleText()
        reader.feed(content[1])
        body = re.sub(r"\n(?:\s*\n){2,}", "\n\n", "".join(reader.parts)).strip()
        row = dict(id="blog:flyburg:" + slug, title=unescape(title[1]), body=body,
                   kind="生活分享", category=topic, source="flyburg", author="羽城",
                   version=digest(page), url=url, license="CC BY-NC-SA 4.0", license_url=LICENSE,
                   license_evidence=url, changes="提取原创正文，移除引文、图像与页面组件。")
        check = dict(row, group="life")
        clean(check)
        if not reject(check):
            row["body"] = check["body"]
            cache.write_text(json.dumps(row, ensure_ascii=False), "utf-8")
            yield row


def main():
    CACHE.mkdir(parents=True, exist_ok=True)
    index = get(SITE)
    rows = list(flyburg())
    for target, topic in reversed(TOPICS.items()):
        area = re.search(r'<h2 id="' + target + r'">.*?</h2>(.*?)(?=<h2|</main>)', index, re.S)
        if not area:
            continue
        paths = list(dict.fromkeys(re.findall(r'<a href="([\w.%/~-]+\.html)">', area[1])))
        for path in paths:
            url = urljoin(SITE, path)
            if not url.startswith(SITE):
                continue
            cache = CACHE / (digest(url + "/v2") + ".json")
            if cache.exists():
                row = json.loads(cache.read_text("utf-8"))
            else:
                time.sleep(.65)
                try:
                    row = article(url, topic)
                except HTTPError as exc:
                    if exc.code != 404:
                        print("Stopped after HTTP", exc.code)
                        save(rows)
                        return
                    continue
                except (OSError, ValueError) as exc:
                    print(type(exc).__name__, url)
                    continue
                if row and not safe(row):
                    row = None
                cache.write_text(json.dumps(row, ensure_ascii=False), "utf-8")
            if row and safe(row) and sum(len(r["body"]) for r in rows) + len(row["body"]) < 1_000_000:
                rows.append(row)
        save(rows)
    save(rows)


def safe(row):
    # Some album notes embed cited verse in inconsistent markup. Leave those pages out.
    if LYRICS.search(row["body"]) or re.search(r"病历|病歷|身上的红点|体检报告|體檢報告", row["title"]):
        return False
    return True


def save(rows):
    if rows:
        tmp = OUTPUT.with_suffix(".tmp")
        tmp.write_text("".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows), "utf-8")
        tmp.replace(OUTPUT)
    print(len(rows), "essays", flush=True)


if __name__ == "__main__":
    main()
