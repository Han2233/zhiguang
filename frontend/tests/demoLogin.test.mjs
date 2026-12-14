import assert from "node:assert/strict";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { demoLoginMiddleware } from "../dev/demoLogin.ts";

const account = { id: "7", phone: "10000260001", email: "lin@community.example.test", password: "fixture-only" };
const user = { id: 7, phone: account.phone, nickname: "林序" };
const token = { accessToken: "test-access", refreshToken: "test-refresh" };
const headers = { host: "127.0.0.1:5173", origin: "http://127.0.0.1:5173" };
const socket = { remoteAddress: "127.0.0.1", localPort: 5173 };

async function request(file, overrides = {}) {
  const req = { url: "/__dev/demo-login", method: "POST", headers, socket, ...overrides };
  const res = {
    statusCode: 200, headers: {},
    setHeader(key, value) { this.headers[key] = value; },
    end(body) { this.body = JSON.parse(body); }
  };
  await demoLoginMiddleware(file)(req, res, () => { res.passed = true; });
  return res;
}

async function fixture(t, lin = account) {
  const dir = await mkdtemp(join(tmpdir(), "zg-demo-test-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const file = join(dir, "accounts.json");
  await writeFile(file, JSON.stringify({ lin }));
  return file;
}

test("demo login is POST-only and requires a loopback client, local host and matching origin", async t => {
  const login = t.mock.method(globalThis, "fetch", () => assert.fail("unexpected upstream login"));
  const file = await fixture(t);
  assert.ok((await request(file, { url: "/api/v1/auth/login" })).passed);
  assert.equal((await request(file, { method: "GET" })).statusCode, 405);
  for (const overrides of [
    { headers: { host: headers.host } },
    { headers: { ...headers, origin: "http://localhost:5174" } },
    { headers: { host: "example.test:5173", origin: "http://example.test:5173" } },
    { socket: { ...socket, remoteAddress: "192.0.2.1" } }
  ]) assert.equal((await request(file, overrides)).statusCode, 403);
  assert.equal(login.mock.callCount(), 0);
});

test("the server selects only the fixture and returns a normal session without credentials", async t => {
  const file = await fixture(t);
  const login = t.mock.method(globalThis, "fetch", async () => Response.json({ user, token, extra: account }));
  const response = await request(file, { body: { identifier: "other" } });
  assert.equal(response.statusCode, 200);
  assert.equal(response.headers["Cache-Control"], "no-store");
  assert.deepEqual(response.body, { user, token });
  const [url, options] = login.mock.calls[0].arguments;
  assert.equal(url, "http://127.0.0.1:8080/api/v1/auth/login");
  assert.equal(options.redirect, "error");
  assert.deepEqual(JSON.parse(options.body), { identifierType: "EMAIL", identifier: account.email, password: account.password });
});

test("refuse a different fixture, wrong account or unavailable backend without forwarding private errors", async t => {
  const file = await fixture(t);
  const wrong = await fixture(t, { ...account, email: "other@example.test" });
  const login = t.mock.method(globalThis, "fetch", async () => Response.json({ user: { ...user, id: 8 }, token }));
  assert.equal((await request(wrong)).statusCode, 503);
  assert.equal(login.mock.callCount(), 0);
  const mismatch = await request(file);
  assert.equal(mismatch.statusCode, 503);
  assert.deepEqual(Object.keys(mismatch.body), ["message"]);
  login.mock.mockImplementation(async () => Response.json(account, { status: 401 }));
  const failure = await request(file);
  assert.equal(failure.statusCode, 503);
  assert.deepEqual(failure.body, mismatch.body);
});
