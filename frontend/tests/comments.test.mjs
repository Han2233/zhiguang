import test from "node:test";
import assert from "node:assert/strict";
import { commentDraft, commentsFor } from "../src/services/comments.ts";
import { commentAnchor, firstPage, matchesSource, moreComments, posted, removed, revealComment } from "../src/pages/discussion.ts";

const root = { id: "9007199254740993", rootId: "9007199254740993", authorName: "林序", authorId: "11",
  body: "第一次借书", createdAt: "2026-12-15T00:35:00Z", replyCount: 3, deleted: false, mine: true, isAuthor: true };
const one = { ...root, id: "9007199254740994", replyCount: 0, parentId: root.id, authorName: "读者", isAuthor: false };
const two = { ...one, id: "9007199254740995", parentId: one.id, replyToName: one.authorName };
const three = { ...one, id: "9007199254740996", parentId: two.id, replyToName: two.authorName };
const later = { ...root, id: "9007199254740997", rootId: "9007199254740997", replyCount: 0 };
const page = { items: [later], nextCursor: "older", total: 5 };

test("a focused path from a later page merges into both cursors once, preserving numeric ID order on ties", () => {
  let state = firstPage(page, { root, parent: two, target: three });
  const top = () => state.threads[0];
  assert.deepEqual(state.threads.map(t => t.root.id), [root.id, later.id]);
  assert.equal(top().open, true);
  assert.deepEqual(top().replies.map(r => r.id), [two.id, three.id]);
  state = moreComments(state, { items: [root], total: 5 });
  state = moreComments(state, { items: [one, two], nextCursor: "next", total: 5 }, root.id);
  assert.equal(state.threads.length, 2);
  assert.equal(top().cursor, "next");
  assert.equal(state.cursor, undefined);
  state = moreComments(state, { items: [three], total: 5 }, root.id);
  assert.equal(top().cursor, null);
  assert.deepEqual(top().replies.map(r => r.id), [one.id, two.id, three.id]);
});

test("sending into an existing thread keeps its cursor, expands it and never counts a replay twice", () => {
  let state = firstPage(page);
  state = posted(state, { ...root, replyCount: 0 });
  state = posted(state, root);
  state = posted(state, one);
  state = posted(state, one);
  assert.equal(state.total, 7);
  assert.equal(state.threads[0].open, true);
  assert.equal(state.threads[0].root.replyCount, 1);
  assert.equal(state.cursor, "older");
});

test("deleting clears the body and attribution, retaining only a root with surviving replies", () => {
  let state = firstPage({ items: [{ ...root, replyCount: 2 }], total: 3 });
  state = moreComments(state, { items: [one, two], total: 3 }, root.id);
  state = removed(state, root);
  const placeholder = state.threads[0].root;
  assert.ok(placeholder.deleted && !placeholder.mine);
  assert.equal(placeholder.authorId, undefined);
  assert.equal(placeholder.body, undefined);
  state = removed(state, one);
  assert.equal(state.threads[0].replies[0].replyToName, "已删除");
  assert.equal(state.threads[0].root.replyCount, 1);
  state = removed(state, two);
  assert.equal(state.threads.length, 0);
  assert.equal(state.total, 0);
});

test("only exact comment hashes activate jumps, keeping AI citation links independent", () => {
  assert.equal(commentAnchor("#comments").section, true);
  assert.equal(commentAnchor("#comment=" + three.id).id, three.id);
  assert.ok(commentAnchor("#reply=" + three.id).reply);
  for (const hash of ["#block=24", "#comment=0", "#comment=5/6", "#comment=9?a", "#reply=-1"]) {
    assert.equal(commentAnchor(hash).id, undefined);
  }
});

test("retry uses the same request key only for identical trimmed content and parent", () => {
  const draft = commentDraft("  评论📚  ", one.id);
  assert.match(draft.requestId, /^[a-f0-9]{32}$/);
  assert.equal(commentDraft("评论📚", one.id, draft), draft);
  assert.notEqual(commentDraft("评论📚", root.id, draft).requestId, draft.requestId);
  assert.notEqual(commentDraft("不同正文", one.id, draft).requestId, draft.requestId);
});

test("guest reads omit credentials, login writes contain no author and all paths preserve long IDs", async t => {
  const requests = [];
  t.mock.method(globalThis, "fetch", async (url, config) => {
    requests.push({ url, ...config });
    return config.method === "DELETE" ? new Response(null, { status: 204 }) : Response.json({});
  });
  const id = "388302262587494400";
  const base = "/api/v1/knowposts/" + id + "/comments";
  const signal = new AbortController().signal;
  await commentsFor(id).page(signal, "p+1", root.id);
  await commentsFor(id).locate(two.id, signal);
  const api = commentsFor(id, "reader");
  const draft = commentDraft("读到了", one.id);
  await api.publish(draft, signal);
  await api.remove(three.id, signal);
  assert.equal(requests[0].headers.Authorization, undefined);
  assert.equal(requests[0].url, base + "?limit=10&rootId=" + root.id + "&cursor=p%2B1");
  assert.equal(requests[1].url, base + "/" + two.id);
  assert.equal(requests[2].headers.Authorization, "Bearer reader");
  assert.deepEqual(JSON.parse(requests[2].body), { body: "读到了", parentId: one.id, requestId: draft.requestId });
  assert.equal(requests[3].method, "DELETE");
  assert.equal(requests[3].url, base + "/" + three.id);
});

test("summaries fetch on demand without passing comment text, credentials or IDs for a guest", async t => {
  const requests = [];
  t.mock.method(globalThis, "fetch", async (url, options) => {
    requests.push({ url, ...options });
    return Response.json({ mode: "empty", total: 0, sampled: 0, points: [] });
  });
  const api = commentsFor("388302262587494400");
  const { signal } = new AbortController();
  assert.equal(requests.length, 0);
  assert.equal((await api.summary(signal)).mode, "empty");
  assert.equal(requests.length, 1);
  const [request] = requests;
  assert.equal(request.url, "/api/v1/knowposts/388302262587494400/comments/summary");
  assert.equal(request.method, "POST");
  assert.equal(request.body, undefined);
  assert.equal(request.headers.Authorization, undefined);
  assert.equal(request.signal, signal);
});

test("summary citations require a matching live human comment, quote and author role", () => {
  const target = { ...three, body: "如果已经归还，就不用再改了。" };
  const ref = { id: target.id, quote: "不用再改", isAuthor: false };
  assert.ok(matchesSource({ root, target }, ref));
  for (const patch of [{ id: two.id }, { body: "别的内容" }, { isAuthor: true }, { assistant: true }, { deleted: true }]) {
    assert.equal(matchesSource({ root, target: { ...target, ...patch } }, ref), false);
  }
});

test("revealing a summary source preserves existing threads, paging and older loaded replies", () => {
  const state = moreComments(firstPage({ ...page, items: [later, root] }), { items: [one], total: 5, nextCursor: "more" }, root.id);
  const focused = revealComment(state, { root, parent: two, target: three });
  assert.equal(focused.threads[0], state.threads[0]);
  assert.equal(focused.threads[1].cursor, "more");
  assert.deepEqual(focused.threads[1].replies.map(r => r.id), [one.id, two.id, three.id]);
  const fromOffPage = revealComment(firstPage(page), { root, parent: two, target: three });
  assert.equal(fromOffPage.threads[0].open, true);
  assert.deepEqual(fromOffPage.threads.map(t => t.root.id), [root.id, later.id]);
  assert.equal(fromOffPage.cursor, "older");
});
