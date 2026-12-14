import test from "node:test";
import assert from "node:assert/strict";
import { displayAnswer } from "../src/pages/liveAnswer.ts";

const delta = text => ({ type: "delta", text });
const claim = text => ({ type: "claim", text, line: 1, endLine: 1, quote: "原文" });
const done = { type: "done" };

test("paint the first character before the model finishes, then the rest and its citation in order", async () => {
  const events = [];
  const verified = claim("你👩‍💻好。");
  let continueReading;
  const answer = displayAnswer(new AbortController().signal, async emit => {
    emit(delta("你👩‍💻好"));
    await new Promise(resolve => { continueReading = resolve; });
    emit(verified);
    emit(done);
  }, event => events.push(event));
  assert.deepEqual(events, [delta("你")]);
  continueReading();
  await answer;
  assert.deepEqual(events, [delta("你"), delta("👩‍💻"), delta("好"), delta("。"), verified, done]);
});

test("discard interrupts a burst, keeping earlier citations and no queued draft", async () => {
  const events = [];
  const verified = claim("第一条。");
  const discard = { type: "discard" };
  await displayAnswer(new AbortController().signal, async emit => {
    emit(delta("第一条。"));
    emit(verified);
    emit(delta("不能保留的草稿"));
    emit(discard);
    assert.deepEqual(events, [delta("第"), verified, discard]);
    emit(done);
  }, event => events.push(event));
  assert.deepEqual(events, [delta("第"), verified, discard, done]);
});

test("stop cancels queued characters even after the transport has finished", async () => {
  const controller = new AbortController();
  const events = [];
  const result = displayAnswer(controller.signal, async emit => {
    emit(delta("正在生成"));
    emit(claim("正在生成"));
    emit(done);
  }, event => events.push(event));
  await Promise.resolve();
  controller.abort();
  await result;
  await new Promise(resolve => setTimeout(resolve, 40));
  assert.deepEqual(events, [delta("正")]);
});

test("a network error or a failed source lookup aborts painting", async () => {
  const events = [];
  await assert.rejects(displayAnswer(new AbortController().signal, async emit => {
    emit(delta("不完整"));
    throw new Error("断开");
  }, event => events.push(event)), /断开/);
  await assert.rejects(displayAnswer(new AbortController().signal, async emit => {
    emit(delta("另一条"));
    emit(claim("另一条"));
    emit(done);
  }, event => {
    if (event.type === "claim") throw new Error("引文失效");
    events.push(event);
  }), /引文失效/);
  assert.deepEqual(events.map(event => event.text), ["不", "另", "一", "条"]);
});

test("a terminal event without verification drops the remaining text", async () => {
  for (const end of [done, { type: "insufficient", text: "未找到依据。" }]) {
    const events = [];
    await displayAnswer(new AbortController().signal, async emit => {
      emit(delta("草稿不保留"));
      emit(end);
    }, event => events.push(event));
    assert.deepEqual(events, [delta("草"), end]);
  }
});

test("a short sentence received together with its citation is also painted incrementally", async () => {
  const verified = claim("短句。");
  const events = [];
  const answer = displayAnswer(new AbortController().signal, async emit => {
    emit(verified);
    emit(done);
  }, event => events.push(event));
  assert.deepEqual(events, [delta("短")]);
  await answer;
  assert.deepEqual(events, [delta("短"), delta("句"), delta("。"), verified, done]);
});
