import test from "node:test";
import assert from "node:assert/strict";
import { loadOverview, matchesOverview, overviewScope } from "../src/pages/searchOverview.ts";

test("uses loaded distinct public results and requires both a term and two documents", () => {
  const hits = [{ id: "2" }, { id: "1", visible: "private" }, { id: "2" }, { id: "3", visible: "public" }];
  assert.equal(overviewScope("", hits), null);
  assert.equal(overviewScope("食谱", hits.slice(0, 3)), null);
  const scope = overviewScope(" 早餐 ", hits);
  assert.deepEqual(scope.ids, ["2", "3"]);
  assert.equal(scope.label, "总结这 2 篇");
  assert.match(scope.question, /关于「早餐」/);
});
test("freezes at 100 visible matches and truncates the topic without splitting emoji", () => {
  const hits = Array.from({ length: 120 }, (_, n) => ({ id: String(n + 1) }));
  const scope = overviewScope("🌱".repeat(500), hits);
  assert.equal(scope.label, "总结前 100 篇");
  assert.equal(scope.ids.at(-1), "100");
  assert.ok(scope.question.isWellFormed() && scope.question.length <= 400);
  assert.ok(matchesOverview(scope.ids, scope.ids.map(postId => ({ postId })).reverse()));
  assert.ok(!matchesOverview(scope.ids, scope.ids.slice(1).map(postId => ({ postId }))));
  assert.ok(!matchesOverview(scope.ids, scope.ids.map(() => ({ postId: "1" }))));
});

test("collects pages in order and uses the actual distinct public count", async () => {
  const calls = [];
  const signal = new AbortController().signal;
  const scope = await loadOverview("茶", [{ id: "2" }, { id: "4" }], "a", async (after, passedSignal) => {
    assert.equal(passedSignal, signal);
    calls.push(after);
    return after === "a"
      ? { items: [{ id: "4" }, { id: "8", visible: "private" }, { id: "3" }], nextAfter: "b", hasMore: true }
      : { items: [{ id: "5" }], nextAfter: null, hasMore: false };
  }, signal);
  assert.deepEqual(calls, ["a", "b"]);
  assert.deepEqual(scope.ids, ["2", "4", "3", "5"]);
  assert.match(scope.question, /总结这 4 篇/);
});

test("stops fetching once the hundredth distinct result is reached", async () => {
  const loaded = Array.from({ length: 99 }, (_, index) => ({ id: String(index + 1) }));
  const calls = [];
  const scope = await loadOverview("行李", loaded, "a", async after => {
    calls.push(after);
    return { items: [{ id: "50" }, { id: "101" }, { id: "100" }], nextAfter: "b", hasMore: true };
  }, new AbortController().signal);
  assert.deepEqual(calls, ["a"]);
  assert.equal(scope.ids.length, 100);
  assert.equal(scope.ids.at(-1), "101");
});

test("rejects failed pages and repeated or missing cursors without returning a partial scope", async () => {
  const loaded = [{ id: "5" }, { id: "9" }];
  const signal = new AbortController().signal;
  await assert.rejects(loadOverview("茶", loaded, "a", async () => { throw new Error("offline"); }, signal), /offline/);
  await assert.rejects(loadOverview("茶", loaded, "a", async () =>
    ({ items: [], nextAfter: "a", hasMore: true }), signal), /Invalid search pagination/);
  await assert.rejects(loadOverview("茶", loaded, "a", async () =>
    ({ items: [], nextAfter: null, hasMore: true }), signal), /Missing search cursor/);
});

test("an aborted collection won't produce a batch even if an in-flight page succeeds", async () => {
  const controller = new AbortController();
  await assert.rejects(loadOverview("茶", [{ id: "1" }], "a", async () => {
    controller.abort();
    return { items: [{ id: "2" }], hasMore: false, nextAfter: null };
  }, controller.signal), { name: "AbortError" });
});
