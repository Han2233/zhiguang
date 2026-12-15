"""Expand local text coverage with additional full pages from the downloaded Wikimedia dumps."""
from collections import Counter
from itertools import chain
import json
import re

from build import HOME, clean, digest, reject, units
from collect_books import articles as encyclopedia, wikibooks_articles
from collect_travel import articles as guides

SHELVES = {
    "心理与学习": "超普通心理学 小组建模讨论脚本集 Web2.0和新興學習技術 WebQuest網路探究",
    "文化与历史": "世界歷史 中國歷史 世界历史 高中历史 文言",
    "语言学习": "英语 高中英语 日语 日語 现代标准汉语 拉丁語 福州語 捷克語 世界語 滿語 满语 臺灣話 英語",
    "自然观察": "紐約植物圖鑑 自然科学 初中科学 中学生物 高中生物",
    "厨房实践": "食譜 食谱",
    "数理与思维": "高中物理 经典力学 微积分学 数理统计 高中数学（版聊式）",
    "创作工具": "Blender 3D︰從入門到精通 LibreOffice 3.4入门 LaTeX",
}
TOPICS = {name: label for label, names in SHELVES.items() for name in names.split()}
SKIP = re.compile(r"目錄|目录|導覽|讨论页|索引|附錄|附录|練習題答案|習題答案|版權|徵稿|沙盒|維護|使用者:|用户:|編輯室|模板:|待翻譯|心理異常|心理治療|[武槍枪炮彈弹]器")


def category(title):
    return None if SKIP.search(title) else TOPICS.get(title.split("/")[0])


def export(name, candidates, limit, budget):
    output = HOME / "input" / f"extra_{name}.jsonl"
    with (output.parent / f"{name}.jsonl").open(encoding="utf-8") as file:
        existing = {json.loads(line)["id"] for line in file}
    options = []
    for item in candidates:
        if item["id"] in existing or SKIP.search(item["title"]):
            continue
        row = dict(item, group=name)
        clean(row)
        b = row["body"]
        if reject(row) or len(re.findall("[一-鿿]", b)) < max(220, 0.22 * len(b)):
            continue
        # Don't use stub lists and navigation-only articles as reading tasks.
        if b.count("。") < 6 or max(map(len, b.splitlines())) < 45 or row["units"] > 210_000:
            continue
        options.append(item)
    chosen, total = [], 0
    for item in sorted(options, key=lambda r: (units(r["body"]) <= 32_000, digest(r["id"]))):
        size = units(item["body"])
        if total + size <= budget:
            chosen.append(item)
            total += size
        if len(chosen) >= limit:
            break
    if not chosen:
        raise ValueError(f"No new usable {name} articles")
    path = output.with_suffix(".tmp")
    with path.open("w", encoding="utf-8") as out:
        for row in chosen:
            out.write(json.dumps(row, ensure_ascii=False) + "\n")
    path.replace(output)
    print(name, len(chosen), "of", len(options), "UTF16", total, Counter(r["category"] for r in chosen), flush=True)


if __name__ == "__main__":
    raw = HOME / "raw"
    export("books", chain(encyclopedia(raw / "books/wikipedia", True, minimum=720),
                          wikibooks_articles(raw / "books/dump.xml.bz2", category, minimum=720)), 750, 3_800_000)
    export("travel", guides(raw / "travel/dump.xml.bz2", 820), 680, 2_100_000)
