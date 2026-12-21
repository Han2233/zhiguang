import test from "node:test";
import assert from "node:assert/strict";
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import { answerError, readArticleAnswer } from "../src/services/articleAnswer.ts";
import { markSourceLines, sourceBlockIndices } from "../src/pages/articleSource.ts";
import { numberCitations, quotePreview } from "../src/pages/chatCitations.ts";

const article = "第一段。\r\n\r\n重复的句子。\r\n下行。";
const progress = { type: "progress", text: "正在读原文。" };
const claim = { type: "claim", text: "原文有两行。", quote: "重复的句子。\n下行。", line: 3, endLine: 4 };
const insufficient = { type: "insufficient", text: "文中未提到原因。" };
const done = { type: "done" };
const frame = event => "data: " + JSON.stringify(event) + "\n\n";

function wire(input, chunkBytes = 32) {
  const bytes = new TextEncoder().encode(input);
  return new ReadableStream({
    start(controller) {
      for (let i = 0; i < bytes.length; i += chunkBytes) controller.enqueue(bytes.slice(i, i + chunkBytes));
      controller.close();
    }
  });
}

async function events(input, chunks) {
  const result = [];
  await readArticleAnswer(wire(input, chunks), article, event => result.push(event));
  return result;
}

test("one-byte chunks split Chinese characters, JSON and CRLF; ignore other SSE fields", async () => {
  const stream = ": keepalive\nid: 0\nretry: 1000\nevent: message\n" + [progress, claim, done].map(frame).join("");
  for (const separator of ["\n", "\r", "\r\n"]) {
    assert.deepEqual(await events(stream.replaceAll("\n", separator), 1), [progress, claim, done]);
  }
});

test("multiline data, insufficient answer and terminal with no claims", async () => {
  const pretty = 'data: {"type":\ndata: "insufficient", "text":"文中未提到原因。"}\n\n';
  assert.deepEqual(await events(pretty + frame(done)), [insufficient, done]);
  assert.deepEqual(await events(frame(done)), [done]);
});

test("read resolves and cancels a kept-open stream immediately on done", async () => {
  let cancelled = false;
  const stream = new ReadableStream({
    start(c) { c.enqueue(new TextEncoder().encode(frame(done))); },
    cancel() { cancelled = true; }
  });
  await readArticleAnswer(stream, article, () => {});
  assert.equal(cancelled, true);
});

test("an incomplete stream rejects even after a valid claim, including truncated done", async () => {
  for (const ending of ["", 'data: {"type":"done"}\n', 'data: {"type":"']) {
    await assert.rejects(events(frame(claim) + ending), /连接已中断/);
  }
});

test("server withdrawal and transport failure after an emitted claim reject the round", async () => {
  const received = [];
  const withdrawn = { type: "error", text: "原文已更新或暂不可读，请刷新后重试。" };
  await assert.rejects(readArticleAnswer(wire(frame(claim) + frame(withdrawn)), article, e => received.push(e)),
    error => error.refresh && error.message === withdrawn.text);
  assert.deepEqual(received, [claim]);
  const bytes = new TextEncoder().encode(frame(claim));
  const broken = new ReadableStream({
    start(controller) { controller.enqueue(bytes); },
    pull(controller) { controller.error(new Error("socket interrupted")); }
  });
  await assert.rejects(readArticleAnswer(broken, article, () => {}), /socket interrupted/);
});

test("reject bad JSON, incorrect range, invented quote, mixed answer modes and fourth claim", async () => {
  for (const bad of ["data: nope\n\n", frame({ ...claim, quote: "原文没有这句" }), frame({ ...claim, line: 0 }),
    frame({ ...claim, endLine: 5 }), frame({ ...claim, line: 1, endLine: 1 }),
    frame(insufficient) + frame(claim), frame(claim) + frame(insufficient), frame(claim).repeat(4)]) {
    await assert.rejects(events(bad + frame(done)), /完整核对/);
  }
});

test("unknown backend messages stay out of HTTP and stream errors", async () => {
  const raw = "upstream vendor failure with internal parameters";
  for (const status of [400, 401, 403, 404, 409, 429, 503]) {
    assert.ok(!answerError(status, raw).message.includes(raw));
  }
  await assert.rejects(events(frame({ type: "error", text: raw })), error => !error.message.includes(raw));
  assert.equal(answerError(409, null).refresh, true);
});

test("ReactMarkdown positions identify a repeated sentence, tight nested list, fenced code, GFM table and quote", () => {
  const md = "重复的句子。\n\n- 列项一\n- 列项二\n  - 子项\n\n重复的句子。\n\n```ts\nlet a = 1;\n```\n\n| 名称 | 内容 |\n| --- | --- |\n| 乙 | 四分钟 |\n\n> 第一段\n>\n> 第二段";
  const html = renderToStaticMarkup(React.createElement(ReactMarkdown, {
    remarkPlugins: [remarkGfm], rehypePlugins: [markSourceLines]
  }, md));
  const blocks = [...html.matchAll(/<(\w+) data-source-start="(\d+)" data-source-end="(\d+)"/g)]
    .map(([, tag, start, end]) => ({ tag, start: Number(start), end: Number(end) }));
  function targets(from, to = from) {
    return sourceBlockIndices(blocks, from, to).map(i => [blocks[i].tag, blocks[i].start, blocks[i].end]);
  }
  assert.deepEqual(targets(7), [["p", 7, 7]]);
  assert.deepEqual(targets(5), [["li", 5, 5]]);
  assert.deepEqual(targets(10), [["pre", 9, 11]]);
  assert.deepEqual(targets(15), [["tr", 15, 15]]);
  assert.deepEqual(targets(14), [["table", 13, 15]]);
  assert.deepEqual(targets(19), [["p", 19, 19]]);
  assert.deepEqual(targets(7, 10), [["p", 7, 7], ["pre", 9, 11]]);
});

test("article references reuse exact passages without merging identical quotes on different lines", () => {
  const repeated = { ...claim, line: 1, endLine: 2 };
  const { references, passages } = numberCitations({
    claims: [claim, repeated, { ...claim }].map(c => ({ text: c.text, citations: [c] }))
  });
  assert.deepEqual(passages.map(p => p.numbers), [[1], [2], [1]]);
  assert.deepEqual(references, [claim, repeated]);
});

test("quote previews match the rendered words and preserve literal code and ambiguous markup", () => {
  const quote = "**第一版**故意不用数据库。";
  assert.equal(quotePreview(quote, "第一版故意不用数据库。用一个集合。"), "第一版故意不用数据库。");
  assert.equal(quotePreview("借出 `B07`", "借出 B07"), "借出 B07");
  assert.equal(quotePreview(quote, "代码示例 " + quote), quote);
  assert.equal(quotePreview(quote, "文章未包含此句。"), quote);
});

test("article text deltas survive byte boundaries and can be discarded before a verified claim", async () => {
  const delta = { type: "delta", text: "正在生成 😊" };
  const space = { type: "delta", text: " " };
  const discard = { type: "discard" };
  assert.deepEqual(
    await events([delta, space, { ...discard, text: null }, delta, claim, done].map(frame).join(""), 1),
    [delta, space, discard, delta, claim, done]
  );
});

test("article delta cannot bypass quote verification or stream completion", async () => {
  const delta = { type: "delta", text: "待核对" };
  const received = [];
  await assert.rejects(
    readArticleAnswer(wire([delta, { ...claim, quote: "伪造的原句" }, done].map(frame).join("")),
      article, event => received.push(event)),
    /未能完整核对/
  );
  assert.deepEqual(received, [delta]);
  await assert.rejects(events(frame(delta)), /连接已中断/);
});

test("an article explanation commits streamed text without inventing a citation", async () => {
  const delta = { type: "delta", text: "比如，" };
  const explanation = { type: "explanation", text: "比如，把灯设为开，重复按也还是亮着。" };
  assert.deepEqual(await events([progress, delta, explanation, done].map(frame).join("")),
    [progress, delta, explanation, done]);
  for (const invalid of [[explanation, claim], [claim, explanation], [explanation, insufficient],
    [explanation, delta], [{ ...explanation, quote: claim.quote }], [{ ...explanation, text: "字".repeat(401) }]]) {
    await assert.rejects(events([...invalid, done].map(frame).join("")), /完整核对/);
  }
});

test("reader keeps safe throttle messages distinct from model failure", () => {
  const text = "提问有点快，稍等片刻再试吧。";
  assert.equal(answerError(0, text).message, text);
  assert.doesNotMatch(answerError(0, "provider detail").message, /provider detail/);
});

test("a safe timeout after a discarded draft fails without completing the answer", async () => {
  const text = "知光这次有点慢，请稍后再试。";
  const received = [];
  const wireText = [{ type: "delta", text: "未完成的草稿" }, { type: "discard" }, { type: "error", text }]
    .map(frame).join("");
  await assert.rejects(readArticleAnswer(wire(wireText), article, event => received.push(event.type)),
    error => error.message === text);
  assert.deepEqual(received, ["delta", "discard"]);
});

test("verified excerpts are a separate fallback and cannot mix with drafts or claims", async () => {
  const excerpt = { ...claim, type: "excerpt", text: "原文摘录" };
  assert.deepEqual(await events([progress, excerpt, excerpt, done].map(frame).join("")), [
    progress, excerpt, excerpt, done
  ]);
  for (const invalid of [
    [excerpt, claim], [claim, excerpt], [{ type: "delta", text: "起草" }, excerpt],
    [excerpt, excerpt, excerpt], [{ ...excerpt, quote: "原文没有这句" }]
  ]) {
    await assert.rejects(events([...invalid, done].map(frame).join("")), /完整核对/);
  }
});
