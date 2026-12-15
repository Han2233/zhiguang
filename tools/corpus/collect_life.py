"""Extract original Chinese personal essays from three CC BY-NC-SA blog snapshots."""
import hashlib
import html
import json
from pathlib import Path
import re
import tarfile
from urllib.parse import quote
from urllib.request import Request, urlopen

BASE = Path(__file__).resolve().parents[2] / ".local/corpus"
# Hash only README + candidate articles. Never extract archives to disk or pull site images.
SITES = {
    "hulatu/hulatu_blog": ("胡拉图", "472a2c4fabcb0b8931335ab8e1a24db629849181",
                           "6b616adfd18eb8f315d0e93337e94d31b3e0c8211b6bfb775420a5cd4ef0a8cf"),
    "guanqr/blog": ("guanqr", "485b63a9a3dfd2f4d1bd9c2ec3eb4f54547144ea",
                    "e3ecf7929c9969f8a76394e75b661786c7de2de9d135449944419f2b3be67904"),
    "L33Z22L11/blog-v3": ("纸鹿", "4bce2cbb8ec9fa3feb92a312714434f5ea984f4d",
                          "a3e822f14c51874590de635f074274d89c6f5feaf3eeac970cc50da4e6b8fa70"),
}
TAGS = {
    "books": "阅读书评", "films": "影视观后", "hobbies": "兴趣收藏", "ideas": "日常随笔",
    "school": "校园生活", "travels": "个人游记", "健康": "生活习惯", "学习": "学习经验",
    "思考": "个人成长", "记录": "日常随笔", "运动": "运动健身", "饮食": "饮食体验",
    "生活": "日常随笔", "杂谈": "日常随笔",
}
LICENSE_URL = "https://creativecommons.org/licenses/by-nc-sa/4.0/"


def extract(stream):
    files = {}
    with tarfile.open(fileobj=stream, mode="r|gz") as archive:
        for member in archive:
            name = member.name.partition("/")[2]
            if name.startswith("static/"):
                break  # content precedes static/ in these pins
            if member.isfile() and (name == "README.md" or (
                name.endswith(".md") and name.startswith(("content/zh/life/", "content/posts/"))
            )):
                if member.size > 2_000_000:
                    raise ValueError(name)
                files[name] = archive.extractfile(member).read().decode("utf-8")
    return files


def verify(files, fingerprint):
    digest = hashlib.sha256()
    for name, text in files.items():
        digest.update(name.encode() + b"\0" + hashlib.sha256(text.encode()).digest())
    if digest.hexdigest() != fingerprint or "creativecommons.org/licenses/by-nc-sa/4.0/" not in files["README.md"]:
        raise ValueError("Archive or licence changed. Review source before use.")


def load(repo, rev, fingerprint):
    folder = BASE / "raw/life"
    folder.mkdir(parents=True, exist_ok=True)
    path = folder / (rev + ".json")
    if path.exists():
        files = json.loads(path.read_text("utf-8"))
    else:
        request = Request("https://codeload.github.com/{}/tar.gz/{}".format(repo, rev),
                          headers={"User-Agent": "ZhiguangCorpus/1.0"})
        with urlopen(request, timeout=60) as stream:
            files = extract(stream)
        verify(files, fingerprint)
        temp = path.with_suffix(".tmp")
        temp.write_text(json.dumps(files, ensure_ascii=False), encoding="utf-8")
        temp.replace(path)
    verify(files, fingerprint)
    return files


def clean(body):
    body = re.sub(r"(?s)<!--.*?-->|{{[<%].*?[>%]}}", "", body)
    body = re.sub(r"(?m)^\s*(?:::.*|#(?:title|content|header|summary|default)|\[[^\]\n]+\]:\s*http.*)$", "", body)
    body = re.sub(r"!\[[^\]\n]*\]\([^\n]*?\)(?:\{[^}]*\})?", "", body)
    body = re.sub(r"\[([^\]\n]*)\]\([^\n]*?\)(?:\{[^}]*\})?", r"\1", body)
    body = re.sub(r"</?(?:center|span|small|strong|img|video|figure|div|p|a|br|link|blur)\b[^>]*>", "", body)
    body = re.sub(r"(?m)^\s*(?:[-*]+|[>|]+|https?://\S+)\s*$", "", body)
    body = re.sub(r"(?m)[ \t]+$", "", body)
    return re.sub(r"\n{3,}", "\n\n", html.unescape(body)).strip()


def records(repo):
    author, rev, fingerprint = SITES[repo]
    for path, raw in load(repo, rev, fingerprint).items():
        if path.endswith("_index.md") or not path.startswith("content/"):
            continue
        content = re.match(r"\A(---|\+\+\+)\n(.*?)\n\1\n(.*)", raw, flags=re.S)
        if not content:
            continue
        front, body = content.group(2, 3)

        def field(key):
            m = re.search(r"(?m)^" + key + r" *[=:] *(.+?)\s*$", front)
            return m[1].strip("[]\" '") if m else ""

        topic = path.split("/")[3] if repo == "guanqr/blog" else field("categories")
        if topic not in TAGS or not field("title") or field("draft") == "true":
            continue
        if any(field(k) for k in ("author", "license", "copyright", "password", "hidden")):
            continue
        if re.search("转载自|轉載自|禁止转载|禁止轉載|谢绝转载|未經許可|未经许可|版权所有|版權所有|禁止爬|尚未完成|原文作者|来稿|CC BY", raw, re.I):
            continue
        body = clean(body)
        if len(body) < 280 or len(re.findall(r"[\u3400-\u9fff]", body)) < len(body) * 0.4:
            continue
        if re.search(r"(?:^|\n)[ \t]*(?:[{}]|::|\$|[<@#]\w+\b)|\{\{|\}\}|!\[|\]\(", body):
            continue
        yield {
            "id": "blog:" + repo + ":" + path,
            "title": field("title"), "body": body, "date": field("date")[:10],
            "source": repo.split("/")[0].lower(), "author": author, "version": rev,
            "url": "https://github.com/{}/blob/{}/{}".format(repo, rev, quote(path)),
            "license": "CC BY-NC-SA 4.0", "license_url": LICENSE_URL,
            "license_evidence": "https://github.com/{}/blob/{}/README.md".format(repo, rev),
            "changes": "仅选个人原创栏目，移除页面元数据、模板、图像和链接标记。",
            "category": TAGS[topic], "kind": "生活分享",
        }


if __name__ == "__main__":
    rows = [row for repo in SITES for row in records(repo)]
    dest = BASE / "input/life.jsonl"
    dest.parent.mkdir(parents=True, exist_ok=True)
    temp = dest.with_suffix(".tmp")
    temp.write_text("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows), encoding="utf-8")
    temp.replace(dest)
    print(len(rows), "essays")
