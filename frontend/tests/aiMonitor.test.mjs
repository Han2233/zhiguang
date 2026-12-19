import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { canMonitor, watchMonitor, totalUsage, formatCost } from "../src/services/aiMonitor.ts";

test("only explicit approval for the supplied session opens the monitor", async t => {
  const replies = ["true", 1, false, true];
  t.mock.method(globalThis, "fetch", async (url, options) => {
    assert.equal(url, "/api/v1/ai-monitor/access");
    assert.equal(options.headers.Authorization, "Bearer session");
    return Response.json({ allowed: replies.shift() });
  });
  const signal = new AbortController().signal;
  for (const expected of [false, false, false, true])
    assert.equal(await canMonitor("session", signal), expected);
});

test("hidden pages cancel work, late responses are ignored and revocation stops polling", async t => {
  const previous = globalThis.document;
  globalThis.document = Object.assign(new EventTarget(), { hidden: false });
  let stream;
  t.after(() => {
    stream?.stop();
    if (previous === undefined) delete globalThis.document;
    else globalThis.document = previous;
  });
  const queue = [], events = [];
  t.mock.method(globalThis, "fetch", (url, { signal }) =>
    new Promise(resolve => queue.push({ url, signal, resolve })));
  stream = watchMonitor("session", 15, data => events.push(data.requests),
    () => events.push("offline"), () => events.push("denied"));
  function hide(hidden) {
    document.hidden = hidden;
    document.dispatchEvent(new Event("visibilitychange"));
  }
  assert.equal(queue[0].url, "/api/v1/ai-monitor?minutes=15");
  hide(true);
  assert.equal(queue[0].signal.aborted, true);
  assert.equal(queue.length, 1);
  hide(false);
  queue[1].resolve(Response.json({ requests: 9 }));
  queue[0].resolve(Response.json({ requests: 8 }));
  await setImmediate();
  assert.deepEqual(events, [9]);
  const retry = stream.refresh();
  queue[2].resolve(new Response(null, { status: 503 }));
  await retry;
  const denied = stream.refresh();
  queue[3].resolve(new Response(null, { status: 403 }));
  await denied;
  hide(false);
  await stream.refresh();
  assert.equal(queue.length, 4);
  assert.deepEqual(events, [9, "offline", "denied"]);
});

test("distinguishes no model call from missing billing and does not double-count cached input", () => {
  const call = { input: 10, cached: 3, output: 7, costCny: 0.001 };
  assert.deepEqual(totalUsage([]), { tokens: 0, cost: 0 });
  assert.deepEqual(totalUsage([call, call]), { tokens: 34, cost: 0.002 });
  assert.deepEqual(totalUsage([call, {}]), { tokens: null, cost: null });
  assert.equal(formatCost(null), "—");
  assert.equal(formatCost(0.00001), "< ¥0.0001");
});
