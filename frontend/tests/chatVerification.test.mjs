import test from "node:test";
import assert from "node:assert/strict";
import { ApiError } from "../src/services/apiClient.ts";
import { expiredLogin, retryableContextCheck } from "../src/services/chatVerification.ts";

test("verification can resume after a network error, invalid response, or transient HTTP failure", () => {
  for (const error of [new TypeError("offline"), new SyntaxError("malformed response"),
    ...[408, 429, 500, 502, 503, 504].map(status => new ApiError(status, "", null))]) {
    assert.equal(retryableContextCheck(error), true);
    assert.equal(expiredLogin(error), false);
  }
});

test("verification never offers recovery of a context denied by the server", () => {
  for (const status of [400, 401, 403, 404, 409, 410]) {
    const error = new ApiError(status, "", null);
    assert.equal(retryableContextCheck(error), false);
    assert.equal(expiredLogin(error), status === 401 || status === 403);
  }
});

test("only an explicit false response confirms that a context is unavailable", async t => {
  const { checkSearchAnswer } = await import("../src/services/searchAssistant.ts");
  let payload;
  t.mock.method(globalThis, "fetch", async () => Response.json(payload));
  const check = () => checkSearchAnswer("context", "token", new AbortController().signal);
  payload = { valid: false };
  assert.equal(await check(), false);
  payload = { valid: true };
  assert.equal(await check(), true);
  for (const invalid of [null, {}, { valid: "false" }]) {
    payload = invalid;
    await assert.rejects(check, SyntaxError);
  }
});
