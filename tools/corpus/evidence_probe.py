"""Compare the same fixed evidence anchors against isolated Java revisions. Never call a model."""
import argparse
import base64
from collections import Counter
import json
from pathlib import Path
import subprocess
import tempfile
from build import HOME, ROOT, units

PATH = Path("backend/src/main/java/com/tongji/llm/rag")
RUNNER = Path(__file__).with_name("EvidenceProbe.java")


def run_java(revision, inputs):
    classes = ROOT / "backend/target/classes"
    if not classes.is_dir():
        raise RuntimeError("Compile backend classes first")
    with tempfile.TemporaryDirectory(dir=HOME) as temp:
        sources = []
        for name in ("CommunityRanker", "CommunityEvidence", "ReadingPassage"):
            path = PATH / (name + ".java")
            body = ((ROOT / path).read_bytes() if revision == "work" else
                    subprocess.check_output(["git", "show", f"{revision}:{path}"], cwd=ROOT))
            file = Path(temp) / path.name
            file.write_bytes(body)
            sources.append(file)
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", classes, "-d", temp, *sources, RUNNER], check=True)
        result = subprocess.run(["java", "-Xmx240m", "-cp", f"{temp}:{classes}", "com.tongji.llm.rag.EvidenceProbe"],
                                input=inputs, capture_output=True, check=False)
        if result.returncode != 0:
            raise RuntimeError(result.stderr.decode("utf-8"))
        for row in result.stdout.splitlines():
            yield [(int(b.split(b":")[0]), base64.b64decode(b.split(b":")[1]).decode())
                   for b in row.split(b"\t") if b]


def load(sources):
    with (HOME / "articles.jsonl").open(encoding="utf-8") as source:
        rows = {r["id"]: r for r in map(json.loads, source)}
    cases = []
    for filename in sources:
        with (HOME / filename).open(encoding="utf-8") as questions:
            for q in map(json.loads, questions):
                article = rows[q["id"]]
                body = article["body"]
                quote = q["quote"]
                if body.count(quote) != 1:
                    raise ValueError(q["id"] + " needs a unique anchor")
                offset = body.index(quote)
                start = units(body[:offset])
                if q["position"] != ("early", "middle", "late")[min(2, 3 * start // article["units"])]:
                    raise ValueError(q["id"] + " position drift")
                if q.get("sha256") and q["sha256"] != article["sha256"]:
                    raise ValueError(q["id"] + " source changed")
                cases.append({**q, "title": article["title"], "url": article["url"], "author": article["author"],
                              "license": article["license"], "sha256": article["sha256"], "file": filename,
                              "units": article["units"], "body": body, "offset": start,
                              "line": body.count("\n", 0, offset) + 1,
                              "left": body[max(0, offset - 60):offset],
                              "right": body[offset + len(quote):offset + len(quote) + 55], "results": {}})
    return cases


def evaluate(cases, revisions):
    inputs = b"".join(b"\t".join(base64.b64encode(c[k].encode()) for k in ("title", "question", "body"))
                      + b"\n" for c in cases)
    for rev in revisions:
        results = list(run_java(rev, inputs))
        if len(results) != len(cases):
            raise ValueError("Missing results for " + rev)
        for case, blocks in zip(cases, results):
            size = sum(units(text) for _, text in blocks)
            if size > 8000 or len(blocks) > 24:
                raise ValueError("Exceeded budget")
            hit = False
            for line, text in blocks:
                if text not in case["body"]:
                    raise ValueError("Invalid passage")
                if case["quote"] in text:
                    if text.count(case["quote"]) != 1 or line + text.split(case["quote"])[0].count("\n") != case["line"]:
                        raise ValueError("Citation location differs")
                    hit = True
            case["results"][rev] = {"hit": hit, "units": size, "blocks": len(blocks)}
        print(rev, sum(c["results"][rev]["hit"] for c in cases), "/", len(cases),
              Counter(c["position"] for c in cases if c["results"][rev]["hit"]))
    for c in cases:
        del c["body"]
        print(" ".join("+" if r["hit"] else "-" for r in c["results"].values()),
              c["position"], c["offset"], c["title"][:20], c["question"][:40])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--questions", nargs="+", default=["reader-questions.jsonl", "extra-questions.jsonl"])
    parser.add_argument("--revisions", nargs="+", default=["5cf489f", "a2ea1c4", "work"])
    parser.add_argument("--output", default="evidence-results.json")
    args = parser.parse_args()
    cases = load(args.questions)
    evaluate(cases, args.revisions)
    (HOME / args.output).write_text(json.dumps(cases, ensure_ascii=False, indent=2), encoding="utf-8")
