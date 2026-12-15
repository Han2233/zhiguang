"""Build an offline article browser from a local JSONL corpus."""

import argparse
import json
from pathlib import Path
from tempfile import NamedTemporaryFile


CORPUS = Path(__file__).resolve().parents[2] / ".local/corpus"
PAGE = r"""<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
<title>知光 · 测试文章库</title>
<style>
:root{font:16px/1.65 system-ui,sans-serif;color:#262321;background:#f7f5f2;--accent:#ab381d;--line:#e8e0d9;--muted:#6b615c}
*{box-sizing:border-box}body{margin:0}header{padding:20px clamp(16px,4vw,48px);background:#fff;border-bottom:1px solid var(--line)}
h1{font-size:1.25rem;margin:0 0 13px;display:flex;align-items:center;gap:9px}
h1:before{content:"✦";color:white;background:#cc3915;border-radius:10px;font-size:20px;display:grid;place-items:center;width:32px;height:32px}h2{line-height:1.3;margin:0 0 12px}label{display:grid;gap:4px;font-size:.85rem;color:var(--muted)}
.filters{display:flex;gap:10px;flex-wrap:wrap}.search{flex:1;min-width:200px}
input,select,button{font:inherit;color:inherit}input,select{height:40px;border:1px solid var(--line);border-radius:8px;padding:0 10px;background:#fff;min-width:0}
:focus-visible{outline:2px solid var(--accent);outline-offset:2px}
main{display:grid;grid-template-columns:minmax(240px,320px) minmax(0,1fr);max-width:1280px;margin:auto;padding:20px;gap:20px;align-items:start}
section,article{background:#fff;border:1px solid var(--line);border-radius:12px;overflow:hidden}
article{padding:clamp(16px,4vw,44px)}.results{padding:12px;max-height:72vh;overflow:auto}#count{color:var(--muted);font-size:.85rem;margin:0 0 8px}
#more{width:100%;margin-top:8px;padding:9px;border:0;border-radius:8px;background:#f7f5f2;color:var(--accent);cursor:pointer}#listing{display:grid;gap:4px}#listing button{text-align:left;cursor:pointer;border:0;background:transparent;padding:8px 10px;border-radius:6px}
#listing button:hover,#listing button[aria-pressed=true]{background:#f8ece7}#listing button[aria-pressed=true]{box-shadow:inset 3px 0 var(--accent)}
small{display:block;color:var(--muted);font-size:.8rem}a{color:var(--accent)}.meta{font-size:.9rem;color:var(--muted);margin:0 0 12px}
details{display:inline-block;margin-left:12px;color:var(--muted);font-size:.87rem}summary{cursor:pointer}[hidden]{display:none!important}#credits{font-size:.85rem;overflow-wrap:anywhere;margin:12px 0}
pre{font:inherit;line-height:1.85;white-space:pre-wrap;overflow-wrap:anywhere;margin:20px 0 0;border-top:1px solid var(--line);padding-top:16px}
@media(max-width:680px){main{grid-template-columns:1fr;padding:12px;gap:12px}.results{max-height:34vh}.filters>label:not(.search){flex:1}.search{flex-basis:100%}}
</style>
</head>
<body>
<header>
<h1>知光 · 测试文章库</h1>
<div class="filters">
<label class="search">搜文章<input id="query" type="search" placeholder="输入标题或正文关键词"></label>
<label>范围<select id="scope"><option value="all">全部</option><option value="everyday">生活分享、问答和实用指南</option><option value="social">本次新增</option><option value="core">核心 500</option></select></label>
<label>类型<select id="kind"><option value="">全部类型</option></select></label>
<label>分类<select id="category"><option value="">全部分类</option></select></label>
<label>长度<select id="length"><option value="">全部长度</option><option value="0">≤1,000</option><option value="1">1,001–8,000</option><option value="2">8,001–32,000</option><option value="3">＞32,000</option></select></label>
</div>
</header>
<main>
<section class="results" aria-label="搜索结果">
<p id="count" role="status"></p>
<div id="listing"></div><button type="button" id="more" hidden></button>
</section>
<article aria-label="正文">
<h2 id="title" tabindex="-1"></h2>
<p class="meta" id="metadata"></p>
<a id="original" target="_blank" rel="noopener noreferrer" hidden>查看原文 ↗</a>
<details id="byline" hidden><summary>署名与许可</summary><ul id="credits"></ul></details>
<pre id="body"></pre>
</article>
</main>
<script type="application/json" id="dataset">__DATASET__</script>
<script>
const $ = (id) => document.getElementById(id);
const data = JSON.parse($("dataset").textContent);
$("dataset").remove();
const fmt = new Intl.NumberFormat("zh-CN");
let selected = null;
let timer;
const length = (row) => Number.isInteger(row.units) ? row.units : String(row.body || "").length;
const bucket = (n) => n <= 1000 ? 0 : n <= 8000 ? 1 : n <= 32000 ? 2 : 3;
const everyday = new Set(["生活分享", "生活指南", "问答", "菜谱分享"]);
const searchable = new WeakMap();
function matchesTerms(row, terms) {
  if (!terms.length) return true;
  if (!searchable.has(row)) searchable.set(row, (row.title + " " + row.body).normalize("NFKC").toLowerCase());
  return terms.every(term => searchable.get(row).includes(term));
}
let matches = [];
let shown = 0;
const pageSize = 80;
for (const kind of [...new Set(data.map(row => row.kind).filter(Boolean))].sort((a,b) => a.localeCompare(b,"zh-CN"))) {
  $("kind").add(new Option(kind,kind));
}
for (const category of [...new Set(data.map((row) => row.category).filter(Boolean))].sort((a,b) => a.localeCompare(b,"zh-CN"))) {
  $("category").add(new Option(category,category));
}
function webUrl(value) {
  try {
    const url = new URL(value);
    return ["https:", "http:"].includes(url.protocol) && !url.username && !url.password ? url.href : null;
  } catch {
    return null;
  }
}
function renderDetail(row, anchor = "") {
  selected = row;
  $("title").textContent = row ? row.title : "没有符合条件的文章";
  $("metadata").textContent = row ? [
    row.category, row.kind, fmt.format(length(row)) + " 字符", row.author, row.license, row.date ?? row.published,
  ].filter(Boolean).join(" · ") : "";
  const body = $("body");
  body.replaceChildren();
  let inCode = false;
  for (const line of row ? row.body.split("\n") : []) {
    if (line.startsWith("```")) inCode = !inCode;
    if (!inCode && /^#{1,6} +/.test(line)) {
      const heading = document.createElement("strong");
      heading.textContent = line.replace(/^#{1,6} +/, "");
      body.append(heading, "\n");
    } else if (anchor && line.includes(anchor)) {
      const index = line.indexOf(anchor);
      const mark = document.createElement("mark");
      mark.textContent = anchor;
      body.append(line.slice(0,index), mark, line.slice(index + anchor.length) + "\n");
    } else body.append(line + "\n");
  }
  const url = row && webUrl(row.url);
  $("original").hidden = !url;
  if (url) $("original").href = url;
  else $("original").removeAttribute("href");
  const credits = $("credits");
  credits.replaceChildren();
  const attribution = row?.credits?.length ? row.credits : row?.license_url ? [row] : [];
  for (const credit of attribution) {
    if (!credit || typeof credit !== "object") continue;
    const label = [credit.author || credit.username || credit.name || credit.role, credit.license].filter(Boolean).join(" · ");
    const link = webUrl(credit.url || credit.link);
    if (!label && !link) continue;
    const item = document.createElement("li");
    if (link) {
      const anchor = document.createElement("a");
      anchor.textContent = label || link;
      anchor.href = link;
      anchor.target = "_blank";
      anchor.rel = "noopener noreferrer";
      item.append(anchor);
    } else {
      item.textContent = label;
    }
    const license = webUrl(credit.license_url || row.license_url);
    if (license && license !== link) {
      const terms = document.createElement("a");
      terms.textContent = "许可原文";
      terms.href = license;
      terms.target = "_blank";
      terms.rel = "noopener noreferrer";
      item.append(" · ", terms);
    }
    if (credit.changes) item.append("　", credit.changes);
    credits.append(item);
  }
  $("byline").hidden = !credits.children.length;
  $("byline").open = false;
}
function filter() {
  const terms = $("query").value.normalize("NFKC").trim().toLowerCase().split(/\s+/).filter(Boolean);
  const category = $("category").value;
  const kind = $("kind").value;
  const lengthBucket = $("length").value;
  const scope = $("scope").value;
  matches = data.filter(row =>
    (scope !== "core" || row.core) && (scope !== "social" || row.batch === "social")
    && (scope !== "everyday" || everyday.has(row.kind))
    && (!category || row.category === category) && (!kind || row.kind === kind)
    && (lengthBucket === "" || bucket(length(row)) === Number(lengthBucket))
    && matchesTerms(row, terms));
  $("count").textContent = fmt.format(matches.length) + " 篇 / " + fmt.format(data.length) + " 篇";
  if (!matches.includes(selected)) renderDetail(matches[0] ?? null);
  const index = matches.indexOf(selected);
  if (index >= pageSize) matches.unshift(...matches.splice(index, 1));
  $("listing").replaceChildren();
  document.querySelector(".results").scrollTop = 0;
  shown = 0;
  showMore();
}
function showMore() {
  const output = document.createDocumentFragment();
  for (const row of matches.slice(shown, shown + pageSize)) {
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = row.title;
    button.setAttribute("aria-pressed", String(row === selected));
    const meta = document.createElement("small");
    meta.textContent = [row.kind, fmt.format(length(row)) + " 字符"].filter(Boolean).join(" · ");
    button.append(meta);
    button.addEventListener("click", () => {
      $("listing").querySelector('[aria-pressed="true"]')?.setAttribute("aria-pressed", "false");
      button.setAttribute("aria-pressed", "true");
      renderDetail(row);
      $("title").focus();
    });
    output.append(button);
  }
  shown += output.childElementCount;
  $("listing").append(output);
  $("more").hidden = shown >= matches.length;
  $("more").textContent = "再看 " + Math.min(pageSize, matches.length - shown) + " 篇";
}
$("more").addEventListener("click", showMore);
$("query").addEventListener("input", () => {
  clearTimeout(timer);
  timer = setTimeout(filter, 160);
});
for (const id of ["scope", "kind", "category", "length"]) $(id).addEventListener("change", filter);
function openEvidence() {
  const params = new URLSearchParams(location.hash.slice(1));
  for (const id of ["scope", "kind", "category", "length"]) $(id).selectedIndex = 0;
  $("scope").value = params.get("scope") || "all";
  $("query").value = "";
  const doc = data.find(row => row.id === params.get("id"));
  if (doc) {
    $("scope").value = "all";
    $("query").value = doc.title;
    selected = doc;
    renderDetail(doc, (params.get("quote") ?? "").slice(0,200));
  }
  filter();
  if (doc) requestAnimationFrame(() => ($("body").querySelector("mark") ?? $("title")).scrollIntoView({block:"center"}));
}
window.addEventListener("hashchange", openEvidence);
openEvidence();
</script>
</body>
</html>
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", type=Path, default=CORPUS / "articles.jsonl")
    parser.add_argument("--output", type=Path, default=CORPUS / "preview.html")
    args = parser.parse_args()
    if args.input.resolve() == args.output.resolve():
        parser.error("--input and --output need different paths")
    rows = []
    with args.input.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, 1):
            if line.strip():
                row = json.loads(line)
                if not isinstance(row, dict) or not isinstance(row.get("title"), str) or not isinstance(row.get("body"), str):
                    parser.error(f"invalid article at line {line_number}")
                rows.append(row)
    data = json.dumps(rows, ensure_ascii=False, separators=(",", ":")).replace("<", r"\u003c")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=args.output.parent, delete=False) as temporary:
        path = Path(temporary.name)
        try:
            temporary.write(PAGE.replace("__DATASET__", data, 1))
            temporary.close()
            path.replace(args.output)
        finally:
            path.unlink(missing_ok=True)
    print(f"{len(rows)} articles → {args.output}")


if __name__ == "__main__":
    main()
