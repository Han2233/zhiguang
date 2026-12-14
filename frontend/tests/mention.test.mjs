import test from "node:test";
import assert from "node:assert/strict";
import { commentDraft, commentsFor } from "../src/services/comments.ts";
import { applyPath, awaitingAnswers, firstPage, moreComments, posted, removed } from "../src/pages/discussion.ts";

const question = {
  id: "9007199254740993", rootId: "9007199254740993", mine: true, replyCount: 0,
  body: "这篇文章为什么先不用数据库？", assistantStatus: "pending", createdAt: "2026-12-15T01:50:00Z"
};
const answer = {
  id: "9007199254740994", rootId: question.id, parentId: question.id, mine: false, replyCount: 0,
  assistant: true, authorName: "知光", body: "先练习借还逻辑。", createdAt: "2026-12-15T01:50:10Z"
};
const done = { ...question, assistantStatus: "succeeded", assistantReplyId: answer.id, replyCount: 1 };
const path = { root: done, target: done, assistantReply: answer, total: 2 };

test("typing a name is plain text and opting in or out starts a distinct request", () => {
  const ordinary = commentDraft("@知光 你好");
  assert.ok(!("askAssistant" in ordinary));
  const selected = commentDraft(ordinary.body, undefined, ordinary, true);
  assert.equal(selected.askAssistant, true);
  assert.notEqual(selected.requestId, ordinary.requestId);
  assert.equal(commentDraft("  " + selected.body, undefined, selected, true), selected);
  assert.notEqual(commentDraft(selected.body, undefined, selected).requestId, selected.requestId);
});

test("a completed public answer opens once, stops polling and survives loading older replies", () => {
  let state = posted(firstPage({ items: [], total: 0 }), question);
  assert.deepEqual(awaitingAnswers(state), [question.id]);
  state = applyPath(applyPath(state, path), path);
  state = moreComments(state, { items: [answer], total: 2 }, question.id);
  assert.deepEqual(awaitingAnswers(state), []);
  assert.equal(state.threads[0].open, true);
  assert.deepEqual(state.threads[0].replies, [answer]);
  assert.equal(state.total, 2);
  const withdrawn = removed(state, done);
  assert.deepEqual(withdrawn.threads, []);
  assert.equal(withdrawn.total, 0);
});

test("a permalink works for guests and the server count wins over the older list snapshot", () => {
  const root = { ...done, assistantStatus: null, mine: false };
  const state = firstPage({ items: [], total: 1 }, { ...path, root, target: root });
  assert.equal(state.total, 2);
  assert.deepEqual(state.threads[0].replies, [answer]);
  assert.deepEqual(awaitingAnswers(state), []);
});

test("nested questions keep unrelated replies, hide dependent AI rows and stop polling after withdrawal", () => {
  const root = { ...question, id: "2", rootId: "2", assistantStatus: null, replyCount: 1 };
  const parent = { ...root, id: "3", parentId: root.id, replyCount: 0 };
  const trigger = { ...question, rootId: root.id, parentId: parent.id };
  const generated = { ...answer, rootId: root.id };
  let state = firstPage({ items: [root], total: 2 }, { root, target: parent });
  state = posted(state, trigger);
  assert.deepEqual(awaitingAnswers(state), [trigger.id]);
  assert.deepEqual(awaitingAnswers({ ...state, threads: [{ ...state.threads[0], open: false }] }), []);
  state = applyPath(state, {
    root: { ...root, replyCount: 3 }, parent,
    target: { ...trigger, assistantStatus: "succeeded", assistantReplyId: generated.id },
    assistantReply: generated, total: 4
  });
  state = removed(state, parent);
  assert.equal(state.total, 2);
  assert.equal(state.threads[0].root.replyCount, 1);
  assert.deepEqual(state.threads[0].replies.map(item => item.id), [trigger.id]);
  assert.equal(state.threads[0].replies[0].assistantStatus, "cancelled");
  assert.deepEqual(awaitingAnswers(state), []);
});

test("retry, report and per-article controls use authenticated POST and never carry private chat context", async t => {
  const calls = [];
  t.mock.method(globalThis, "fetch", async (url, options) => {
    calls.push(url);
    assert.equal(options.method, "POST");
    assert.equal(options.headers.Authorization, "Bearer reader");
    assert.equal(options.body, undefined);
    return url.endsWith("/retry") ? Response.json(question) : new Response(null, { status: 204 });
  });
  const api = commentsFor("123", "reader");
  const signal = new AbortController().signal;
  assert.deepEqual(await api.retry(question.id, signal), question);
  await api.report(answer.id, signal);
  await api.setEnabled(false, signal);
  assert.deepEqual(calls, [question.id + "/retry", answer.id + "/report", "assistant?enabled=false"]
    .map(suffix => "/api/v1/knowposts/123/comments/" + suffix));
});
