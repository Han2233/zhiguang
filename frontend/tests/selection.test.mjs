import test from "node:test";
import assert from "node:assert/strict";
import { mapSelection } from "../src/pages/selection.ts";

test("selection maps to its marked source lines and narrows the quoted lines", () => {
  const text = "重复的句子\r\n\r\n下一句\r\n重复的句子";
  assert.deepEqual(mapSelection(text, " 重复的句子 ", 3, 4), {
    kind: "selection", quote: "重复的句子", line: 4, endLine: 4
  });
});

test("rendered bold and inline code still yield a literal Markdown quote", () => {
  const text = "# 示例\n先做 **检查**，再选择 `return` 退出。";
  assert.deepEqual(mapSelection(text, "先做 检查，再选择 return 退出。", 2, 2), {
    kind: "selection", quote: "先做 **检查**，再选择 `return` 退出。", line: 2, endLine: 2
  });
});

test("cross-line selections preserve the original line break and anchor", () => {
  const text = "标题\n\n不甚明白\n\n## 如何开始";
  assert.deepEqual(mapSelection(text, "不甚明白\n如何开始", 3, 5), {
    kind: "selection", quote: "不甚明白\n\n## 如何开始", line: 3, endLine: 5
  });
});

test("ambiguous, out-of-range and oversized selections do not ask", () => {
  assert.equal(mapSelection("重复重复", "重复", 1, 1), null);
  assert.equal(mapSelection("也有 **重复** 和重复", "重复", 1, 1), null);
  assert.equal(mapSelection("一\n二", "一", 2, 2), null);
  assert.equal(mapSelection("一", "一", 1, 2), null);
  const oversized = "字".repeat(501);
  assert.equal(mapSelection(oversized, oversized, 1, 1), null);
});
