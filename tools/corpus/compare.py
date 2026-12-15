"""Render the offline, per-version comparison. Never include the source corpus in Git."""
import json
from pathlib import Path
from urllib.parse import urlencode

from build import HOME

REVISIONS = ("5cf489f", "a2ea1c4", "work")
RANK = ("old_recent_300", "new_full_24", "work_full_24")


def load(name):
    return json.loads((HOME / name).read_text(encoding="utf-8"))


def compare():
    stats = load("stats.json")
    recall = load("mixed-recall-ordinal3.json")
    natural = load("evidence-results.json")
    sections = load("sections-final.json")
    if stats["sha256"] != recall["distractors_sha256"] or recall["ordinal"] != 3:
        raise ValueError("Different dataset or split")
    with (HOME / "articles.jsonl").open(encoding="utf-8") as file:
        versions = {row["id"]: row["sha256"] for row in map(json.loads, file)}
    for item in natural + sections:
        if item["sha256"] != versions.get(item["id"]):
            raise ValueError("Source changed for " + item["id"])
    m = recall["metrics"]["all"]
    series = [["跨文章找对出处", m["questions"], [m[k] for k in RANK]]]
    for label, data in (("按小标题找首段", sections), ("长文口语问题找原句", natural)):
        series.append([label, len(data), [sum(q["results"][k]["hit"] for q in data) for k in REVISIONS]])
    rows = []
    for label, q in [
        ("夜市攻略", next(q for q in sections if "夜生活" in q["question"] and q["title"] == "芬園")),
        ("香港婚礼", next(q for q in natural if q["title"] == "香港")),
        ("仍然漏掉", next(q for q in natural if not q["results"]["work"]["hit"])),
    ]:
        quote = q["quote"]
        if label == "夜市攻略":
            quote = quote.split("，")[0]
        rows.append(dict(label=label, title=q["title"], question=q["question"], text=quote,
                         status=["取到原句" if q["results"][r]["hit"] else "漏掉原句" for r in REVISIONS],
                         note=f'原文第 {q["line"]} 行 · {q["author"]} · {q["license"]}',
                         url="preview.html#" + urlencode({"id": q["id"], "quote": quote})))
    q = next(q for q in recall["examples"] if q["title"] == "都灵")
    positions = [q["candidates"][k] for k in RANK]
    rows.insert(1, dict(label="美术馆", question=q["question"], title=q["title"],
                        text="标准答案为“" + q["answers"][0] + "”",
                        note="台达 DRCD · CC BY-SA 3.0 · 此题仅核对目标文章是否入选",
                        status=[f'来源第 {p.index(q["index"]) + 1} 位' if q["index"] in p else "来源落选"
                                for p in positions],
                        url="https://github.com/DRCKnowledgeTeam/DRCD"))
    return dict(series=series, examples=rows, count=stats["all"]["count"], extra=m["work_improved"],
                lost=m["work_regressed"], old=recall["metrics"]["outside_300"], recent=recall["metrics"]["within_300"])


if __name__ == "__main__":
    data = json.dumps(compare(), ensure_ascii=False).replace("<", r"\u003c")
    template = Path(__file__).with_name("comparison.html").read_text(encoding="utf-8")
    (HOME / "comparison.html").write_text(template.replace("__REPORT__", data), encoding="utf-8")
