"""Auto-generated structural probes, separate from authored reading questions."""
from collections import Counter
import json
import re

from build import HOME, digest, units

HEADING = re.compile(r"(?m)^#{1,6}[ \t]+([^\n#]{3,30})[ \t]*\n[ \t\n]*([^\n#]{32,})")
POSITIONS = ("early", "middle", "late")


def generate(row):
    text = row["body"]
    headings = list(HEADING.finditer(text))
    counts = Counter(m[1].strip() for m in headings)
    seen = set()
    for match in sorted(headings, key=lambda m: digest(row["id"] + "/" + m[1])):
        title, first = (group.strip() for group in match.groups())
        if (len(re.findall("[一-鿿]", title)) < 3 or counts[title] != 1 or len(first) < 32 or
                len(re.findall("[一-鿿]", first[:30])) < 12 or re.search(r"https?:|[<>*|{}]", first[:30])):
            continue
        anchor = first[:24]
        if text.count(anchor) != 1:
            continue
        pos = POSITIONS[3 * units(text[:text.index(anchor)]) // row["units"]]
        if pos in seen:
            continue
        seen.add(pos)
        yield {"id": row["id"], "sha256": row["sha256"], "position": pos,
               "question": f"文中「{title}」这一节开头讲了什么？", "quote": anchor}


if __name__ == "__main__":
    cases = []
    with (HOME / "articles.jsonl").open(encoding="utf-8") as f:
        for row in map(json.loads, f):
            if row["units"] > 8000:
                cases.extend(generate(row))
    with (HOME / "sections.jsonl").open("w", encoding="utf-8") as f:
        for case in cases:
            f.write(json.dumps(case, ensure_ascii=False) + "\n")
    print(len(cases), "section probes from", len(set(c["id"] for c in cases)), "articles")
