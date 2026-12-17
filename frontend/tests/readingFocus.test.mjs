import test from "node:test";
import assert from "node:assert/strict";
import { readingHistory, validFocus } from "../src/pages/readingFocus.ts";
import { readingChat, recoverReading } from "../src/pages/savedChats.ts";
import { answerError } from "../src/services/articleAnswer.ts";

const selection = { kind: "selection", quote: "借出 B07", line: 3, endLine: 3 };
const comment = { kind: "comment", id: "388302262587494400" };
const response = { question: "什么意思？", explanation: "第一次借书。", phase: "done", claims: [], message: "" };

test("follow-ups send only the uninterrupted topic, with all four recent questions", () => {
  const turns = [
    { question: "读这篇" },
    { focus: selection, question: "这是什么意思？" },
    { focus: comment, question: "为什么？" },
    { focus: { ...comment, body: "用户输入" }, question: "举个例子" },
    { focus: comment, question: "怎么写？" },
    { focus: comment, question: "还有呢？" }
  ];
  assert.deepEqual(readingHistory(turns, comment).questions, ["为什么？", "举个例子", "怎么写？", "还有呢？"]);
  assert.deepEqual(readingHistory(turns, { ...comment, id: "1" }).questions, []);
  assert.deepEqual(readingHistory(turns, selection).questions, []);
  assert.deepEqual(readingHistory(turns, undefined).questions, []);
  assert.deepEqual(readingHistory(turns.slice(0, 2), selection).questions, ["这是什么意思？"]);
});

test("saved focus keeps the exact Markdown reference and comment ID without reproducing the comment", () => {
  const data = readingChat("hash", [
    { ...response, focus: { ...selection, preview: "原文预览" } },
    { ...response, focus: { ...comment, authorId: "123", body: "别人的评论" } }
  ]);
  assert.doesNotMatch(JSON.stringify(data), /原文预览|authorId|别人的评论/);
  const restored = recoverReading(data, "hash", "课题\r\n\r\n借出 B07");
  assert.deepEqual(restored.map(t => t.focus), [selection, comment]);
  for (const wrong of ["借出 B07\n\n借出 B08", "标题\n\n借出 B07 借出 B07"]) {
    assert.throws(() => recoverReading(data, "hash", wrong), /无法核对/);
  }
});

test("invalid references cannot silently become whole-article chat", () => {
  for (const bad of [null, { kind: "other" }, { ...comment, id: "0" }, { ...comment, id: "01" },
    { ...comment, id: 1 }, { ...comment, id: "9223372036854775808" }, { ...selection, line: 2 }]) {
    assert.equal(validFocus(bad, ["", "", selection.quote]), false);
  }
  assert.equal(answerError(0, "这条评论已不可见，请选另一条评论。").lostFocus, true);
  assert.equal(answerError(0, "无法核对这段划选，请重新选择。").lostFocus, true);
  assert.equal(answerError(0, "其他错误").lostFocus, false);
});

test("completed answer slots stay aligned and omit quotes and unfinished drafts", () => {
  const turns = Array.from({ length: 35 }, (_, i) => ({
    focus: comment, question: "问题" + i, claims: [{ text: "答复" + i, quote: "引用内容" }],
    pendingText: "未提交的草稿"
  }));
  turns[34] = { ...turns[34], claims: [{ text: "字".repeat(1049) + "𠮷", quote: "引用内容" }] };
  const prior = readingHistory([...turns, { focus: comment, question: "空回答", insufficient: true }], comment);
  assert.deepEqual(prior.questions, ["问题0", ...Array.from({ length: 30 }, (_, i) => "问题" + (i + 5)), "空回答"]);
  assert.deepEqual(prior.previousAnswers, ["答复0", ...Array.from({ length: 29 }, (_, i) => "答复" + (i + 5)), "字".repeat(1049), ""]);
  assert.doesNotMatch(JSON.stringify(prior), /引用内容|未提交的草稿/);
});
