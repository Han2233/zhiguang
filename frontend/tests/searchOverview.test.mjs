import test from "node:test";
import assert from "node:assert/strict";
import { matchesOverview, overviewScope } from "../src/pages/searchOverview.ts";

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
