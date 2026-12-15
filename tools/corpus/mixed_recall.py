"""Compare recent-300 and full-corpus recall on held-back DRCD questions, offline."""
import argparse
from base64 import b64encode
from collections import Counter, defaultdict
from hashlib import sha256
import heapq
import json
import math
from pathlib import Path
import re
import subprocess
import tempfile
from urllib.request import urlopen

from build import HOME, ROOT

TERMS = re.compile(r"[A-Za-z0-9]+|[\u4e00-\u9fff]+")
QUESTION_WORDS = re.compile("是不是|为什么|怎么办|什么|怎么|如何|哪一[个篇]|哪个|怎样|能否|还是")
JAVA_PACKAGE = ROOT / "backend/src/main/java/com/tongji/llm/rag"
DRCD_URL = "https://raw.githubusercontent.com/DRCKnowledgeTeam/DRCD/master/DRCD_dev.json"
DRCD_SHA256 = "e236df03861ba241bd7b29628cd48b3b8e339c60137e041a4358b5320ed61928"
OLD_REVISION = "5cf489f"
NEW_REVISION = "a2ea1c4"


def tokens(text):
    for match in TERMS.finditer(text):
        token = match.group()
        if token[0].isascii():
            yield token.lower()
        else:
            for index in range(len(token) - 1):
                yield token[index:index + 2]


def recall(documents, queries):
    terms_by_query = [set(tokens(QUESTION_WORDS.sub(" ", query))) for query in queries]
    vocabulary = set().union(*terms_by_query)
    postings = defaultdict(list)
    lengths = []
    # Apply title and metadata weights before BM25 saturation. Elasticsearch uses
    # separate field scores and IK. The experiment deliberately holds tokenization fixed.
    for index, (title, metadata, body) in enumerate(documents):
        frequency = Counter()
        length = 0
        for value, weight in ((title, 4), (metadata, 2), (body, 1)):
            for term in tokens(value):
                length += 1
                if term in vocabulary:
                    frequency[term] += weight
        lengths.append(length)
        for term, count in frequency.items():
            postings[term].append((index, count))
    average_length = sum(lengths) / len(lengths)
    penalties = [1.2 * (.25 + .75 * length / average_length) for length in lengths]
    for terms in terms_by_query:
        scores = defaultdict(float)
        for term in sorted(terms):
            matches = postings[term]
            weight = math.log1p((len(documents) - len(matches) + .5) / (len(matches) + .5))
            for index, count in matches:
                scores[index] += weight * 2.2 * count / (count + penalties[index])
        yield heapq.nsmallest(24, scores, key=lambda index: (-scores[index], index))


def encoded(text):
    return b64encode(text.encode("utf-8")).decode("ascii")


def evaluate(documents, queries, shortlists):
    with tempfile.TemporaryDirectory(prefix="zhiguang-recall-") as directory:
        work = Path(directory)
        historical_sources = []
        components = ("CommunityRanker", "CommunityEvidence", "ReadingPassage")
        for revision, prefix in ((OLD_REVISION, "Old"), (NEW_REVISION, "Base")):
            for component in components:
                source = (JAVA_PACKAGE / (component + ".java")).relative_to(ROOT)
                code = subprocess.check_output(["git", "show", f"{revision}:{source}"], cwd=ROOT, text=True)
                for symbol in components:
                    code = code.replace(symbol, prefix + symbol)
                destination = work / (prefix + component + ".java")
                destination.write_text(code, encoding="utf-8")
                historical_sources.append(str(destination))
        classes = ROOT / "backend/target/classes"
        java_source = Path(__file__).with_name("MixedRecall.java")
        working_sources = [str(JAVA_PACKAGE / (component + ".java")) for component in components]
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", str(classes), "-d", str(work),
                        str(java_source), *historical_sources, *working_sources], check=True, cwd=ROOT)
        with subprocess.Popen(["java", "-Xmx320m", "-cp", f"{work}:{classes}", "com.tongji.llm.rag.MixedRecall"],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as process:
            process.stdin.write(f"{len(documents)}\n")
            for document in documents:
                process.stdin.write("\t".join(map(encoded, document)) + "\n")
            results = []
            for query, shortlist in zip(queries, shortlists):
                process.stdin.write(encoded(query) + "\t" + ",".join(map(str, shortlist)) + "\n")
                process.stdin.flush()
                line = process.stdout.readline()
                if not line:
                    break
                results.append([list(map(int, value.split(","))) if value else []
                                for value in line.rstrip("\n").split("\t")])
            process.stdin.close()
            if process.wait() or len(results) != len(queries):
                raise RuntimeError("Ranker did not return one row per question")
            return results


def load_benchmark(download):
    benchmark = HOME / "raw/benchmark/DRCD_dev.json"
    if benchmark.exists():
        raw = benchmark.read_bytes()
    elif download:
        with urlopen(DRCD_URL, timeout=25) as response:
            raw = response.read(3_000_001)
        if len(raw) > 3_000_000:
            raise ValueError("DRCD request exceeded the local size budget")
    else:
        raise FileNotFoundError(f"{benchmark}. Pass --download to fetch the pinned data.")
    if sha256(raw).hexdigest() != DRCD_SHA256:
        raise ValueError("DRCD development data do not match the pinned SHA-256")
    if not benchmark.exists():
        benchmark.parent.mkdir(parents=True, exist_ok=True)
        temporary = benchmark.with_suffix(".tmp")
        temporary.write_bytes(raw)
        temporary.replace(benchmark)
    return json.loads(raw)["data"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ordinal", type=int, choices=(2, 3), default=2)
    parser.add_argument("--output", type=Path, default=Path("mixed-recall.json"))
    parser.add_argument("--download", action="store_true", help="Fetch the pinned DRCD development set if absent")
    args = parser.parse_args()
    data = load_benchmark(args.download)
    documents = []
    examples = []
    for index, article in enumerate(data):
        title = article["title"]
        documents.append((title, "", "\n\n".join(p["context"] for p in article["paragraphs"])))
        questions = [question for paragraph in article["paragraphs"] for question in paragraph["qas"]]
        if len(questions) >= args.ordinal:
            question = questions[args.ordinal - 1]
            examples.append({"index": index, "title": title, "question": question["question"],
                             "answers": list(dict.fromkeys(a["text"] for a in question["answers"]))})
    extra = HOME / "articles.jsonl"
    with extra.open(encoding="utf-8") as file:
        for line in file:
            article = json.loads(line)
            documents.append((article["title"], article.get("category", ""), article["body"]))
    questions = [row["question"] for row in examples]
    shortlists = list(recall(documents, questions))
    variants = ("old_recent_300", "new_recent_300", "new_full_24", "work_full_24")
    counts = {"all": Counter(), "within_300": Counter(), "outside_300": Counter()}
    for row, candidates, shortlist in zip(examples, evaluate(documents, questions, shortlists), shortlists):
        row["candidates"] = dict(zip(variants, candidates))
        row["shortlist"] = shortlist
        expected = row["index"]
        hit = [expected in group for group in candidates]
        for group in ("all", "within_300" if expected < 300 else "outside_300"):
            count = counts[group]
            count["questions"] += 1
            count["shortlist_has_source"] += expected in shortlist
            for variant, matched in zip(variants, hit):
                count[variant] += matched
            count["improved"] += hit[2] and not hit[0]
            count["regressed"] += hit[0] and not hit[2]
            count["work_improved"] += hit[3] and not hit[2]
            count["work_regressed"] += hit[2] and not hit[3]
    result = {"drcd_articles": len(data), "distractors": len(documents) - len(data),
              "drcd_sha256": DRCD_SHA256, "ordinal": args.ordinal,
              "distractors_sha256": sha256(extra.read_bytes()).hexdigest(),
              "baseline": OLD_REVISION, "current": NEW_REVISION, "metrics": counts, "examples": examples}
    output = HOME / args.output
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(counts, ensure_ascii=False))


if __name__ == "__main__":
    main()
