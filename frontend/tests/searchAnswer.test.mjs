import test from "node:test";
import assert from "node:assert/strict";
import { readSearchAnswer, SearchAnswerError } from "../src/services/searchAnswerEvents.ts";
import { numberCitations } from "../src/pages/chatCitations.ts";

const source = {
  postId: "390160067753807872", title: "两扇食堂窗口", author: "作者", version: "v1",
  contentSha256: "ab".repeat(32), quote: "五张卡不能保证", line: 3, endLine: 3
};
const cited = { ...source, quote: "下一次一定能赶上", line: 5, endLine: 5 };
const sources = { type: "sources", sources: [source] };
const claim = { type: "claim", text: "文中没有保证下次能赶上。", citations: [cited] };
const done = { type: "done", contextId: "opaque-context" };
const noEvidence = { type: "insufficient", text: "没有找到相关知文。" };

async function read(events, onEvent) {
  const encoder = new TextEncoder();
  const wire = events.map(event => "data: " + JSON.stringify(event) + "\r\n\r\n").join("");
  const received = [];
  await readSearchAnswer(new ReadableStream({
    start(controller) {
      for (const byte of encoder.encode(wire)) controller.enqueue(Uint8Array.of(byte));
      controller.close();
    }
  }), event => {
    received.push(event);
    onEvent?.(event);
  });
  return received;
}

test("sources precede claims and citations can point at a different passage in the same document", async () => {
  const progress = { type: "progress", text: "查找原文…" };
  assert.deepEqual(await read([progress, sources, claim, done]), [progress, sources, claim, done]);
});

test("reject a citation whose article, version or SHA was absent from model inputs", async () => {
  for (const changed of [{ postId: "390160067753807873" }, { version: "v2" }, { contentSha256: "8".repeat(64) }]) {
    const received = [];
    await assert.rejects(read([sources, { ...claim, citations: [{ ...cited, ...changed }] }, done],
      event => received.push(event.type)), /未能核对/);
    assert.deepEqual(received, ["sources"]);
  }
});

test("a revoked dependency fails even after sending a verified claim", async () => {
  const received = [];
  await assert.rejects(read([sources, claim, { type: "error", code: "SOURCE_CHANGED" }, done],
    event => received.push(event.type)), error => error instanceof SearchAnswerError && error.invalidatesContext);
  assert.deepEqual(received, ["sources", "claim"]);
});

test("empty search terminates without a reusable context", async () => {
  const received = await read([noEvidence, { type: "done" }]);
  assert.equal(received[1].contextId, undefined);
  await assert.rejects(read([sources, claim, { type: "done" }]), /未能核对/);
});

test("missing terminal event rejects a previously displayed claim", async () => {
  await assert.rejects(read([sources, claim]), /连接已中断/);
});

test("model interruption can still leave links to checked source previews", async () => {
  const interrupted = { type: "insufficient", text: "暂时无法完成总结，可以先查看原文。" };
  assert.deepEqual(await read([sources, claim, interrupted, done]), [sources, claim, interrupted, done]);
});

test("chat numbers exact passages in first-use order, reusing a number across claims", () => {
  const other = { ...source, postId: "123", title: "另一篇" };
  const repeated = { ...cited, line: 9, endLine: 9 };
  const { references, passages } = numberCitations({
    sources: [other, source],
    claims: [
      { text: "先引用第五行。", citations: [cited, { ...cited }] },
      { text: "再引用另一段相同文字。", citations: [repeated, cited] }
    ]
  });
  assert.deepEqual(passages.map(p => p.numbers), [[1], [2, 1]]);
  assert.deepEqual(references, [cited, repeated, other]);
});

test("without an answer, available originals are still listed once per article", () => {
  const { references, passages } = numberCitations({ sources: [source, cited], claims: [] });
  assert.deepEqual(passages, []);
  assert.deepEqual(references, [source]);
});

test("search text arrives incrementally and discard works across chunk boundaries", async () => {
  const delta = { type: "delta", text: "正在生成 😊" };
  const space = { type: "delta", text: " " };
  const discard = { type: "discard" };
  assert.deepEqual(await read([sources, delta, space, { ...discard, text: null }, delta, claim, done]),
    [sources, delta, space, discard, delta, claim, done]);
});

test("search requires a source before preview text and rejects revoked or incomplete streams", async () => {
  const delta = { type: "delta", text: "待核对" };
  await assert.rejects(read([delta, sources, claim, done]), /未能核对/);
  const received = [];
  await assert.rejects(read([sources, delta, { type: "error", code: "SOURCE_CHANGED" }],
    event => received.push(event.type)), error => error instanceof SearchAnswerError && error.invalidatesContext);
  assert.deepEqual(received, ["sources", "delta"]);
  await assert.rejects(read([sources, delta]), /连接已中断/);
});

test("search without matches can answer and preserve a context for the next question", async () => {
  const emptySources = { type: "sources", sources: [] };
  const explanation = { type: "explanation", text: "可以把它理解为重复执行后，最终状态仍然相同。" };
  assert.deepEqual(await read([emptySources, explanation, done]), [emptySources, explanation, done]);
  assert.deepEqual(await read([sources, explanation, done]), [sources, explanation, done]);
  for (const invalid of [[explanation, done], [emptySources, explanation, { type: "done" }],
    [sources, claim, explanation, done], [sources, explanation, claim, done],
    [sources, { ...explanation, citations: [cited] }, done],
    [emptySources, explanation, noEvidence, done]]) {
    await assert.rejects(read(invalid), /未能核对/);
  }
});

test("accepts 100 distinct sources and a checked citation from the last article", async () => {
  const batch = Array.from({ length: 100 }, (_, i) => ({ ...source, postId: String(i + 1) }));
  const scope = { type: "sources", sources: batch };
  const endClaim = { ...claim, citations: [{ ...cited, postId: "100" }] };
  assert.deepEqual(await read([scope, endClaim, done]), [scope, endClaim, done]);
  await assert.rejects(read([{ ...scope, sources: [...batch, { ...source, postId: "101" }] }, done]), /未能核对/);
});

test("busy events explain the account limit without displaying arbitrary provider errors", async () => {
  const text = "上一条还在处理，等它答完再问吧。";
  await assert.rejects(read([{ type: "error", code: "BUSY", text }]),
    error => error instanceof SearchAnswerError && error.message === text && !error.invalidatesContext);
  await assert.rejects(read([{ type: "error", code: "BUSY", text: "provider detail" }]),
    error => error instanceof SearchAnswerError && !error.message.includes("provider detail"));
});

test("only checked temporary SSE failures can retain previously retrieved titles", async () => {
  for (const code of ["FIRST_TEXT_TIMEOUT", "stream_timeout", "CIRCUIT_OPEN", "budget_exhausted"]) {
    await assert.rejects(read([sources, { type: "error", code, text: "provider detail" }]),
      error => error instanceof SearchAnswerError && error.retainSources && !error.message.includes("provider detail"));
  }
  for (const code of ["DEADLINE", "SOURCE_CHANGED", "CONTEXT_EXPIRED", "unknown"]) {
    await assert.rejects(read([sources, { type: "error", code }]),
      error => error instanceof SearchAnswerError && !error.retainSources);
  }
});
