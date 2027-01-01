import assert from "node:assert/strict";
import test from "node:test";
import { rounded, signedNumber } from "../lib/numbers.ts";
import { retryDelay } from "../lib/retry.ts";
import { anySignal, timeoutSignal } from "../lib/api.ts";

test("a change that rounds to zero shows no sign and no minus zero", () => {
  assert.equal(signedNumber(-0.004, 2), "0.00");
  assert.equal(signedNumber(-0.04, 1), "0.0");
  assert.equal(signedNumber(0.006, 2), "+0.01");
  assert.equal(signedNumber(-1.234, 2), "-1.23");
  assert.ok(Object.is(rounded(-0.0001, 2), 0));
  assert.equal(signedNumber(NaN, 2), "NaN");
});

test("failed polls back off to the usual poll or a minute, and honour Retry-After", () => {
  assert.equal(retryDelay(15000, 1), 5000);
  assert.equal(retryDelay(15000, 2), 10000);
  assert.equal(retryDelay(15000, 5), 15000); // never slower than the usual poll
  assert.equal(retryDelay(3600e3, 1), 5000);
  assert.equal(retryDelay(3600e3, 10), 60000); // an hourly poll retries at most once a minute
  assert.equal(retryDelay(2000, 3), 2000);
  assert.equal(retryDelay(15000, 1, 30000), 30000);
});

test("the signal stand-ins abort like AbortSignal.any and AbortSignal.timeout", async () => {
  const any = AbortSignal.any, timeout = AbortSignal.timeout;
  try {
    AbortSignal.any = undefined;
    AbortSignal.timeout = undefined;
    const a = new AbortController();
    const s = anySignal([a.signal, timeoutSignal(10_000)]);
    assert.equal(s.aborted, false);
    a.abort("stop");
    assert.equal(s.aborted, true);
    assert.equal(s.reason, "stop");
    const t = timeoutSignal(5);
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(t.aborted, true);
    assert.equal(t.reason.name, "TimeoutError");
    const done = new AbortController();
    done.abort();
    assert.equal(anySignal([done.signal]).aborted, true);
  } finally {
    AbortSignal.any = any;
    AbortSignal.timeout = timeout;
  }
});

test("a 429 or 503 carries the server's Retry-After", async () => {
  const { get, ApiError } = await import("../lib/api.ts");
  const original = globalThis.fetch;
  try {
    globalThis.fetch = async () => new Response("{}", { status: 429, headers: { "Retry-After": "30" } });
    await assert.rejects(get("/api/v1/watchlist"), (e) => e instanceof ApiError && e.status === 429 && e.retryAfterMs === 30000);
    globalThis.fetch = async () => new Response("{}", { status: 500, headers: { "Retry-After": "30" } });
    await assert.rejects(get("/api/v1/watchlist"), (e) => e instanceof ApiError && e.retryAfterMs === undefined);
  } finally {
    globalThis.fetch = original;
  }
});
