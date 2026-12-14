import test from "node:test";
import assert from "node:assert/strict";
import {
  saveChat, openChat, listAccountChats, removeAccountChat, migrateAccountChats,
  finishGuestTransfer, guestTransferPath
} from "../src/services/chatArchive.ts";
import { shelfKey, writeChat } from "../src/pages/savedChats.ts";

const postId = "388302262587494400";
const article = { kind: "article", articleTitle: "入门", hash: "e".repeat(64),
  turns: [{ question: "怎么学？", claims: [{ type: "claim", text: "从小项目开始。", quote: "小项目", line: 1, endLine: 1 }] }] };
const search = { kind: "search", selected: [], turns: [
  { question: "还要多久？", insufficient: "没有记录。", claims: [], sources: [] }
] };
const signal = new AbortController().signal;

function setup(t, reply) {
  const state = new Map();
  const previous = Object.getOwnPropertyDescriptor(globalThis, "localStorage");
  Object.defineProperty(globalThis, "localStorage", { configurable: true, value: {
    get length() { return state.size; },
    key(i) { return [...state.keys()][i]; },
    getItem(key) { return state.get(key) ?? null; },
    setItem(key, value) { state.set(key, value); },
    removeItem(key) { state.delete(key); }
  } });
  t.after(() => {
    if (previous) Object.defineProperty(globalThis, "localStorage", previous);
    else delete globalThis.localStorage;
  });
  const calls = [];
  t.mock.method(globalThis, "fetch", async (url, options) => {
    const path = new URL(url, "http://localhost");
    const request = { id: path.pathname.split("/").at(-1), method: options.method,
      auth: options.headers.Authorization, query: path.search, body: options.body && JSON.parse(options.body) };
    calls.push(request);
    return reply(request);
  });
  return { state, calls };
}

const success = ({ id, body }) => Response.json({
  id, count: body.data.turns.length, title: body.data.turns[0].question, postId: body.postId,
  updatedAt: (body.expectedUpdatedAt || 1000) + 1
});

test("signed-in save and update use the authenticated API and its version, without a local copy", async t => {
  const { state, calls } = setup(t, success);
  const first = await saveChat("device1", postId, null, article);
  const second = await saveChat("device2", postId, first, article);
  assert.equal(state.size, 0);
  assert.equal(first.id, second.id);
  assert.deepEqual(calls.map(call => call.auth), ["Bearer device1", "Bearer device2"]);
  assert.deepEqual(calls[0].body, { postId, data: article });
  assert.equal(calls[1].body.expectedUpdatedAt, first.updatedAt);
  assert.ok(second.updatedAt > first.updatedAt);
});

test("another browser lists, reads and deletes with no prior local data", async t => {
  const row = { id: "b".repeat(32), count: 1, title: "还要多久？", updatedAt: 8900 };
  const { calls } = setup(t, ({ method, id }) => method === "DELETE" ? new Response(null, { status: 204 }) :
    Response.json(id === "chats" ? { items: [row] } : { data: search, updatedAt: row.updatedAt }));
  const [item] = await listAccountChats("second", signal);
  let actual;
  const mark = await openChat("second", undefined, item.id, signal, async data => { actual = data; });
  assert.deepEqual(actual, search);
  assert.equal(mark.updatedAt, row.updatedAt);
  await removeAccountChat("second", item);
  assert.equal(calls.at(-1).query, "?expectedUpdatedAt=8900");
  assert.ok(calls.every(call => call.auth === "Bearer second"));
});

test("an API failure cannot silently become a guest save, and a mismatched article cannot open", async t => {
  const { state } = setup(t, request => request.method === "GET"
    ? Response.json({ data: article, postId: "11", updatedAt: 340 })
    : Response.json({}, { status: 401 }));
  await assert.rejects(saveChat("bad", postId, null, article), { status: 401 });
  assert.equal(state.size, 0);
  await assert.rejects(openChat("valid", postId, "1".repeat(32), signal, async () => assert.fail()), /不匹配/);
});

test("migration is scoped, coalesces duplicate opens and only removes confirmed copies", async t => {
  const { state, calls } = setup(t, success);
  const own = shelfKey("reader", postId);
  const other = shelfKey("other", postId);
  const guest = shelfKey(null, postId);
  const target = writeChat(localStorage, own, null, article);
  writeChat(localStorage, guest, null, article);
  writeChat(localStorage, other, null, article);
  await Promise.all([migrateAccountChats("reader", "account"), migrateAccountChats("reader", "account")]);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].id, target.id);
  assert.equal(state.size, 2);
  assert.ok(!state.has(own + target.id));
});

test("migration uploads the oldest local conversation first so recent saves stay on top", async t => {
  const { calls, state } = setup(t, success);
  const shelf = shelfKey("reader", postId);
  const newer = "a".repeat(32);
  const older = "b".repeat(32);
  state.set(shelf + newer, JSON.stringify({ updatedAt: 2000, data: article }));
  state.set(shelf + older, JSON.stringify({ updatedAt: 1000, data: article }));
  assert.equal(await migrateAccountChats("reader", "account"), 0);
  assert.deepEqual(calls.map(call => call.id), [older, newer]);
  assert.equal(state.size, 0);
});

test("keep local records if the server refuses them, or if a conflict contains other content", async t => {
  const { state } = setup(t, request => request.method === "PUT" ? Response.json({}, { status: 409 })
    : Response.json({ postId, data: { ...article, hash: "c".repeat(64) } }));
  writeChat(localStorage, shelfKey("reader", postId), null, article);
  assert.equal(await migrateAccountChats("reader", "reader"), 1);
  assert.equal(state.size, 1);
});

test("a guest chooses one conversation, with no automatic upload of other guest data", async t => {
  const { calls, state } = setup(t, success);
  const mark = await saveChat(undefined, postId, null, article);
  await saveChat(undefined, postId, null, article);
  assert.equal(calls.length, 0);
  const route = guestTransferPath({ ...mark, postId, title: "怎么学？" });
  assert.ok(!route.includes(mark.id) && !route.includes("怎么学"));
  const ticket = new URL(route, "http://localhost").searchParams.get("sync");
  await finishGuestTransfer("wrong", "someone", "bad");
  await finishGuestTransfer(ticket, "reader", "account");
  await finishGuestTransfer(ticket, "another", "another");
  assert.equal(calls.length, 1);
  assert.equal(calls[0].id, mark.id);
  assert.equal(calls[0].auth, "Bearer account");
  assert.equal(state.size, 1);
});
