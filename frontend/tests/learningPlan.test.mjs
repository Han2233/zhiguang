import { test, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { clearOtherPlans, currentPlan, openPlanSource, parsePlan, planCitation, preferencesFor,
  rememberPlan, stepKey } from "../src/pages/learningPlan.ts";

const source = { postId: "388302110472671232", version: "v1", contentSha256: "a".repeat(64),
  title: "借书演练", line: 2, endLine: 2, quote: "初始库存是二" };
const prefs = { track: "JAVA", days: 2, advanced: false, goal: "我想多练习判断条件" };
const wire = { steps: [10, 20, 30].map((minutes, i) => ({
  day: i === 2 ? 2 : 1, minutes, title: "演练 " + i, task: "手算", check: "能说出库存", source
})), tips: ["先在纸上画表格", "", "划出变化"], contextId: "private-context" };
beforeEach(() => {
  clearOtherPlans(null);
  const entries = new Map();
  globalThis.localStorage = { getItem: k => entries.get(k), setItem: (k, v) => entries.set(k, v), entries };
});

test("a shorter plan keeps only matching completed exercises, never another account's choices", () => {
  const plan = parsePlan("a", prefs, wire);
  plan.done = plan.steps.map(stepKey);
  rememberPlan("a", plan);
  const local = [...localStorage.entries.values()].join("");
  for (const secret of [prefs.goal, source.quote, wire.tips[0], wire.contextId]) assert.ok(!local.includes(secret));
  clearOtherPlans(null);
  assert.deepEqual(preferencesFor("a", "JAVA"), { ...prefs, goal: "" });
  const shorter = parsePlan("a", { ...prefs, days: 1 }, { ...wire, steps: wire.steps.slice(0, 2), tips: [] });
  assert.deepEqual(shorter.done, plan.done.slice(0, 2));
  assert.deepEqual(parsePlan("b", prefs, wire).done, []);
  assert.deepEqual(parsePlan("a", { ...prefs, advanced: true }, wire).done, []);
  const edited = structuredClone(wire);
  edited.steps[0].source = { ...source, version: "v2" };
  assert.deepEqual(parsePlan("a", prefs, edited).done, plan.done.slice(1));
});

test("article navigation requires the right ticket, owner and post and is forgotten on logout", () => {
  const plan = parsePlan("a", prefs, wire);
  rememberPlan("a", plan);
  const ticket = openPlanSource("a", plan, plan.steps[1]);
  assert.equal(planCitation("a", ticket, source.postId).contextId, plan.contextId);
  assert.equal(planCitation("b", ticket, source.postId), null);
  assert.equal(planCitation("a", ticket, "1"), null);
  assert.equal(planCitation("a", "stale", source.postId), null);
  clearOtherPlans(null);
  assert.equal(currentPlan("a", "JAVA"), undefined);
  assert.equal(planCitation("a", ticket, source.postId), null);
});

test("reject incomplete timing, mismatched tips or invalid source coordinates", () => {
  for (const change of [
    response => response.steps.pop(),
    response => response.steps[0].minutes++,
    response => response.tips.shift(),
    response => response.steps[1].day++,
    response => response.steps[0].source.line = 0,
    response => response.steps[0].source.postId = 123
  ]) {
    const copy = structuredClone(wire);
    change(copy);
    assert.throws(() => parsePlan("a", prefs, copy));
  }
  assert.equal(parsePlan("a", prefs, { ...wire, tips: [] }).steps.length, 3);
});
