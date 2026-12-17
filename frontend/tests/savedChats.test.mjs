import test from "node:test";
import assert from "node:assert/strict";
import {
  chatPrefix, listChats, readChat, writeChat, readingChat, searchChat, recoverReading, recoverSearch, shelfKey
} from "../src/pages/savedChats.ts";

class Storage {
  items = new Map();
  get length() { return this.items.size; }
  getItem(key) { return this.items.get(key) ?? null; }
  setItem(key, value) { this.items.set(key, value); }
  key(index) { return [...this.items.keys()][index]; }
  removeItem(key) { this.items.delete(key); }
}

const shelf = shelfKey(null, "388302262587494400");
const body = "借阅记录\r\n\r\n先用集合。";
const claim = { type: "claim", text: "作者建议先用集合。", line: 3, endLine: 3, quote: "先用集合。", preview: "DOM 预览" };
const answer = { id: 1, phase: "done", question: "用什么？", claims: [claim], message: "" };
const article = readingChat("hash", [answer]);
const sources = ["388302262587494400", "388302262587494401"].map((postId, i) => ({
  postId, version: "a".repeat(64), contentSha256: "b".repeat(64), title: "文章" + i, author: "同学",
  quote: "我会先这样思考。", line: 1, endLine: 1
}));
const turn = { id: 1, question: "有哪些角度？", contextId: "临时凭据", sources,
  claims: [{ text: "答案", citations: [sources[0]] }] };

test("explicit snapshots retain only complete turns, never draft text, secrets or temporary references", () => {
  const pending = ["loading", "error", "stopped"].map(phase => ({
    ...answer, question: "未完成", phase, pendingText: "临时草稿"
  }));
  const saved = readingChat("hash", [answer, ...pending]);
  assert.equal(saved.turns.length, 1);
  assert.doesNotMatch(JSON.stringify(saved), /未完成|临时草稿|DOM 预览/);
  const search = searchChat([{ ...turn, accessToken: "登录凭证", pendingText: "半句话" }], []);
  assert.doesNotMatch(JSON.stringify(search), /临时凭据|登录凭证|半句话/);
});

test("reopening the same article verifies the bytes and the exact lines used by a citation", () => {
  const [restored] = recoverReading(article, "hash", body);
  assert.equal(restored.claims[0].line, 3);
  assert.throws(() => recoverReading(article, "newHash", body), /已更新/);
  assert.throws(() => recoverReading(article, "hash", "先用集合。\n\n末段。"), /未能完整核对/);
});

test("guests, different accounts, other articles and search have separate lists", () => {
  const storage = new Storage();
  const scopes = [shelf, shelfKey("guest", "388302262587494400"), shelfKey("guest", "2"),
    shelfKey("a:b", "2"), shelfKey("guest"), shelfKey("a:b")];
  for (const scope of scopes) {
    assert.deepEqual(listChats(storage, scope), []);
    const entry = writeChat(storage, scope, null, article);
    assert.equal(listChats(storage, scope)[0].id, entry.id);
  }
});

test("saving more turns updates one record, starting over writes another and stale edits cannot replace the first", () => {
  const storage = new Storage();
  const first = writeChat(storage, shelf, null, article);
  const longChat = readingChat("hash", Array.from({ length: 10 }, (_, index) => ({ ...answer, id: index + 1 })));
  const changed = writeChat(storage, shelf, first, longChat);
  assert.equal(changed.id, first.id);
  assert.equal(listChats(storage, shelf)[0].count, 10);
  assert.throws(() => writeChat(storage, shelf, first, article), /已更新/);
  const second = writeChat(storage, shelf, null, article);
  assert.equal(storage.length, 2);
  storage.removeItem(shelf + second.id);
  assert.equal(readChat(storage, shelf, changed.id).data.turns.length, 10);
  assert.throws(() => writeChat(storage, shelf, second, article), /已被删除/);
});

test("a failed write leaves the previous conversation readable; corrupt entries can be removed separately", () => {
  const storage = new Storage();
  const mark = writeChat(storage, shelf, null, article);
  storage.setItem(shelf + "broken", "{");
  storage.setItem = () => { throw new Error("quota"); };
  assert.throws(() => writeChat(storage, shelf, mark, article), /quota/);
  assert.deepEqual(listChats(storage, shelf).map(entry => entry.title), ["用什么？", "无法读取的对话"]);
  assert.throws(() => readChat(storage, shelf, "broken"), /损坏/);
  assert.equal(readChat(storage, shelf, mark.id).data.turns[0].question, answer.question);
});

test("restore includes uncited documents and the bounded questions and paired answer texts", () => {
  const selected = sources.map(row => ({ id: row.postId, title: row.title }));
  const many = Array.from({ length: 36 }, (_, i) => ({ ...turn, id: i + 1, question: "问题" + i }));
  const restored = recoverSearch(searchChat(many, selected));
  assert.equal(restored.turns.length, 36);
  assert.deepEqual(restored.selected, selected);
  assert.deepEqual(restored.request.questions, ["问题0", ...Array.from({ length: 31 }, (_, i) => "问题" + (i + 5))]);
  assert.deepEqual(restored.request.sources, sources.map(({ postId, version, contentSha256 }) =>
    ({ postId, version, contentSha256 })));
  assert.deepEqual(restored.request.previousAnswers, Array(32).fill(turn.claims[0].text));
  assert.doesNotMatch(JSON.stringify(restored.request), /思考|临时凭据/);
  assert.equal(restored.turns[0].contextId, undefined);
});

test("search rejects mismatched dependencies, invalid claims and changed document versions", () => {
  const bad = [
    { ...turn, sources: [sources[0]] },
    { ...turn, sources: [sources[0], { ...sources[1], version: "different" }] },
    { ...turn, claims: [{ text: "无效", citations: [{ ...sources[0], postId: "123" }] }] }
  ];
  for (const item of bad) assert.throws(() => recoverSearch(searchChat([turn, item], [])));
});

test("a no-result turn remains readable without creating a fake context", () => {
  const empty = { id: 1, question: "有吗", insufficient: "没有找到", sources: [], claims: [] };
  const restored = recoverSearch(searchChat([empty], []));
  assert.equal(restored.turns[0].insufficient, empty.insufficient);
  assert.deepEqual(restored.request.sources, []);
  assert.deepEqual(recoverSearch(searchChat([empty, turn], [])).request.questions, [turn.question]);
});

test("profile combines old and new article bookmarks with search in latest-first order, scoped to one account", () => {
  const storage = new Storage();
  const owner = "reader:1";
  const first = shelfKey(owner, "388302262587494400");
  const second = shelfKey(owner, "388302262587494401");
  const search = shelfKey(owner);
  const add = (key, data, updatedAt) => storage.setItem(key, JSON.stringify({ data, updatedAt }));
  add(first + "1".repeat(32), article, 10);
  add(search + "2".repeat(32), searchChat([turn], []), 20);
  add(second + "3".repeat(32), readingChat("hash", [answer], "文章二"), 30);
  add(shelfKey("reader:10") + "4".repeat(32), searchChat([turn], []), 40);
  add(shelf + "5".repeat(32), article, 50);
  const list = () => listChats(storage, chatPrefix(owner));
  const entries = list();
  assert.deepEqual(entries.map(row => [row.title, row.postId, row.articleTitle]), [
    [answer.question, "388302262587494401", "文章二"],
    [turn.question, undefined, undefined],
    [answer.question, "388302262587494400", undefined]
  ]);
  assert.doesNotMatch(JSON.stringify(entries), /作者建议|临时凭据|我会先这样思考/);
  for (const item of entries) {
    const key = shelfKey(owner, item.postId);
    assert.equal(readChat(storage, key, item.id).data.turns[0].question, item.title);
  }
  storage.removeItem(shelfKey(owner, entries[0].postId) + entries[0].id);
  assert.equal(list().length, 2);
  assert.equal(listChats(storage, chatPrefix(null)).length, 1);
  assert.equal(listChats(storage, chatPrefix("reader:10")).length, 1);
});

test("restoring explanations keeps real dependencies and distinguishes general search", () => {
  const explanation = "比如，重复把灯设为开，不会让它变成关。";
  const articleExplanation = readingChat("hash", [{ ...answer, claims: [], explanation }]);
  assert.equal(recoverReading(articleExplanation, "hash", body)[0].explanation, explanation);
  assert.throws(() => recoverReading(articleExplanation, "changed", body), /已更新/);
  const sourced = searchChat([{ ...turn, claims: [], explanation }], []);
  assert.equal(recoverSearch(sourced).request.sources.length, 2);
  assert.equal(recoverSearch(sourced).turns[0].explanation, explanation);
  const generalTurn = { ...turn, claims: [], sources: [], explanation };
  const general = searchChat([generalTurn], []);
  assert.deepEqual(recoverSearch(general).request, { sources: [], general: true, questions: [turn.question], previousAnswers: [explanation] });
  assert.throws(() => recoverSearch(searchChat([generalTurn, turn], [])), /已损坏/);
  assert.throws(() => recoverSearch(searchChat([generalTurn], [{ id: sources[0].postId, title: "已选" }])), /已损坏/);
});

test("batch snapshots restore all 100 dependencies and compress later source arrays", () => {
  const batch = Array.from({ length: 100 }, (_, i) => ({ ...sources[0], postId: String(i + 1) }));
  const turns = [{ ...turn, sources: batch, claims: [{ text: "答案", citations: [batch[99]] }] },
    { ...turn, sources: batch.map(source => ({ ...source, quote: "另一处来源预览。" })), claims: [{ text: "后续", citations: [batch[0]] }] }];
  const saved = JSON.parse(JSON.stringify(searchChat(turns, [])));
  assert.equal(saved.turns[0].sources.length, 100);
  assert.ok(!("sources" in saved.turns[1]));
  const result = recoverSearch(saved);
  assert.equal(result.request.sources.length, 100);
  assert.equal(result.turns[1].sources.length, 100);
  assert.equal(result.turns[0].claims[0].citations[0].postId, "100");
  assert.throws(() => recoverSearch(searchChat([turn, ...turns], [])), /损坏/);
  assert.ok(searchChat([turn, turn], []).turns[1].sources);
});
