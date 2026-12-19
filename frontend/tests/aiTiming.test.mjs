import test from "node:test";
import assert from "node:assert/strict";
import { startAiTiming } from "../src/services/aiTiming.ts";

const response = id => new Response(null, { headers: { "X-AI-Request-Id": id } });
const records = () => performance.getEntriesByType("measure").filter(entry => entry.name.startsWith("zhiguang.ai."));

test("correlates only valid IDs and excludes progress, blank deltas, and payload from measures", () => {
  const id = "1".repeat(32);
  const timing = startAiTiming("reader");
  timing.response(response(id));
  timing.event({ type: "progress", text: "正在读取原文" });
  timing.event({ type: "delta", text: " " });
  timing.event({ type: "claim", text: "some private text" });
  timing.finish("completed");
  timing.finish("failed");
  const list = performance.getEntriesByName("zhiguang.ai." + id, "measure");
  assert.equal(list.length, 1);
  const [entry] = list;
  assert.equal(entry.detail.requestId, id);
  assert.equal(entry.detail.outcome, "completed");
  assert.equal(entry.detail.firstTextMs, entry.detail.firstAnswerMs);
  assert.ok(entry.duration >= entry.detail.firstAnswerMs);
  assert.equal(JSON.stringify(entry.detail).includes("private text"), false);

  const uncorrelated = startAiTiming("reader");
  uncorrelated.response(response("possible sensitive data"));
  uncorrelated.finish("failed");
  assert.equal(records().length, 1);
});

test("keeps distinct pending text and terminal outcomes in a bounded list", () => {
  for (let i = 200; i < 305; i++) {
    const timing = startAiTiming("search");
    timing.response(response(i.toString(16).padStart(32, "0")));
    timing.event({ type: "delta", text: "some pending text" });
    timing.finish("cancelled");
  }
  assert.equal(records().length, 100);
  const latest = records().at(-1);
  assert.equal(latest.detail.outcome, "cancelled");
  assert.ok(latest.detail.firstTextMs >= 0);
  assert.equal(latest.detail.firstAnswerMs, undefined);
});

test("distinguishes insufficient evidence from completion and failure", () => {
  const id = "2".repeat(32);
  const timing = startAiTiming("search");
  timing.response(response(id));
  timing.event({ type: "insufficient", text: "引用不足" });
  timing.finish("completed");
  const [entry] = performance.getEntriesByName("zhiguang.ai." + id, "measure");
  assert.equal(entry.detail.outcome, "insufficient");
  assert.equal(entry.detail.firstTextMs, undefined);
});
