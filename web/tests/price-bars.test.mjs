import assert from "node:assert/strict";
import { test } from "node:test";
import { createContextApi } from "../context-api.mjs";
import { serveMockApi } from "../mock-api.mjs";
import * as api from "../lib/api.ts";
import { MAX_BARS_WINDOW_MS, createBarsLoader, parseBarsWindow } from "../price-bars.mjs";

const FROM = Date.parse("2026-10-29T14:00:00Z");
const TO = FROM + MAX_BARS_WINDOW_MS;
const iso = (ms) => new Date(ms).toISOString();
const bar = (ms, c) => ({ t: iso(ms).replace(".000", ""), o: c, h: c, l: c, c, v: 100, n: 3, vw: c });
function upstream(body) {
  const calls = [];
  const fetchImpl = async (url, options) => { calls.push({ url: new URL(url), options }); return Response.json(body); };
  return { calls, fetchImpl };
}
const loader = (fetchImpl, extra = {}) => createBarsLoader({ fetchImpl, keyId: "key", secretKey: "secret", feed: "iex", ...extra });

test("parses the chart window and caps it at six hours", () => {
  assert.equal(MAX_BARS_WINDOW_MS, 21600000);
  assert.deepEqual(parseBarsWindow(new URLSearchParams(""), TO), { from: FROM, to: TO });
  assert.deepEqual(parseBarsWindow(new URLSearchParams({ from: iso(FROM), to: iso(TO) }), TO + 3600000), { from: FROM, to: TO });
  for (const q of [{ from: iso(FROM - 1), to: iso(TO) }, { from: iso(TO), to: iso(TO) }, { from: "nope" }, { to: "nope" },
    { to: "-271821-04-20T00:00:00.000Z" }, { from: "1969-12-31T23:00:00Z", to: "1970-01-01T01:00:00Z" },
    { from: iso(TO + 2 * 86400000), to: iso(TO + 2 * 86400000 + 60000) }]) {
    assert.equal(parseBarsWindow(new URLSearchParams(q), TO), null, JSON.stringify(q));
  }
});

test("requests 5-minute bars for one ticker with server-side keys", async () => {
  const { calls, fetchImpl } = upstream({ bars: [bar(FROM, 24.1)], symbol: "GME", next_page_token: null });
  const data = await loader(fetchImpl, { feed: "sip" })("GME", FROM, TO);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url.origin + calls[0].url.pathname, "https://data.alpaca.markets/v2/stocks/GME/bars");
  assert.deepEqual(Object.fromEntries(calls[0].url.searchParams), { timeframe: "5Min", start: iso(FROM), end: iso(TO), feed: "sip", limit: "100" });
  assert.equal(calls[0].options.headers["APCA-API-KEY-ID"], "key");
  assert.equal(calls[0].options.headers["APCA-API-SECRET-KEY"], "secret");
  assert.deepEqual(data, { ticker: "GME", from: iso(FROM), to: iso(TO), timeframe: "5Min", feed: "sip", bars: [{ at: bar(FROM, 1).t, close: 24.1 }] });
});

test("drops unusable bars, sorts by time and never fills gaps", async () => {
  const m = 300000;
  const { fetchImpl } = upstream({ bars: [bar(FROM + 6 * m, 25), bar(FROM, 24), bar(FROM + m, 0), { ...bar(FROM + 2 * m, 1), c: "x" }, { ...bar(FROM + 3 * m, 1), t: "nope" }, bar(FROM - m, 23), bar(TO + m, 26), bar(FROM + m * 1, 24.2)] });
  const data = await loader(fetchImpl)("GME", FROM, TO);
  assert.deepEqual(data.bars.map((b) => b.close), [24, 24.2, 25]);
});

test("treats a null bar list as an empty window", async () => {
  assert.deepEqual((await loader(upstream({ bars: null, symbol: "GME", next_page_token: null }).fetchImpl)("GME", FROM, TO)).bars, []);
});

test("shares in-flight reads and caches each five-minute window for 60 seconds", async () => {
  const { calls, fetchImpl } = upstream({ bars: [bar(FROM, 24)] });
  let now = 0;
  const load = loader(fetchImpl, { now: () => now });
  const [a, b] = await Promise.all([load("GME", FROM, TO), load("GME", FROM, TO)]);
  assert.strictEqual(a, b);
  now = 59999;
  assert.strictEqual(await load("GME", FROM + 1000, TO + 1000), a);
  assert.equal(calls.length, 1);
  await load("GME", FROM + 300000, TO + 300000);
  assert.equal(calls.length, 2);
  now = 60000;
  await load("GME", FROM, TO);
  assert.equal(calls.length, 3);
});

test("evicts the oldest cached window past 50 entries", async () => {
  const { calls, fetchImpl } = upstream({ bars: [] });
  const load = loader(fetchImpl, { now: () => 0 });
  for (let i = 0; i <= 50; i++) await load("GME", FROM + i * 300000, TO + i * 300000);
  assert.equal(calls.length, 51);
  await load("GME", FROM, TO);
  assert.equal(calls.length, 52);
});

test("rejects bad requests before calling upstream and sanitizes failures with a cooldown", async () => {
  let calls = 0;
  let now = 0;
  let broken = true;
  const load = loader(async () => { calls++; return broken ? new Response("private upstream test-secret", { status: 503 }) : Response.json({ bars: [] }); }, { now: () => now });
  for (const [t, f, e] of [["gme", FROM, TO], ["TOOLONG", FROM, TO], ["GME", FROM - 1, TO], ["GME", TO, TO], ["GME", NaN, TO]]) {
    await assert.rejects(load(t, f, e), { message: "Invalid bars request" });
  }
  assert.equal(calls, 0);
  await assert.rejects(load("GME", FROM, TO), { message: "Price bars unavailable" });
  await assert.rejects(load("GME", FROM, TO), { message: "Price bars unavailable" });
  assert.equal(calls, 1);
  now = 5000;
  broken = false;
  assert.deepEqual((await load("GME", FROM, TO)).bars, []);
  for (const body of [[], { bars: {} }, { bars: "x" }]) {
    await assert.rejects(loader(async () => Response.json(body))("GME", FROM, TO), { message: "Price bars unavailable" });
  }
});

test("has a five-second deadline that aborts upstream and needs credentials", async () => {
  let signal;
  const start = Date.now();
  await assert.rejects(loader((_u, o) => { signal = o.signal; return new Promise(() => {}); })("GME", FROM, TO), { message: "Price bars unavailable" });
  assert.equal(signal.aborted, true);
  assert.ok(Date.now() - start < 6500);
  let calls = 0;
  await assert.rejects(createBarsLoader({ fetchImpl: async () => { calls++; }, keyId: "", secretKey: "" })("GME", FROM, TO), { message: "Price bars unavailable" });
  await assert.rejects(loader(async () => { calls++; }, { feed: "otc" })("GME", FROM, TO), { message: "Price bars unavailable" });
  assert.equal(calls, 0);
});

test("rejects a truncated page instead of dropping the newest bars", async () => {
  const { fetchImpl } = upstream({ bars: [bar(FROM, 24.1)], symbol: "GME", next_page_token: "x" });
  await assert.rejects(loader(fetchImpl)("GME", FROM, TO), /Price bars unavailable/);
});

function reply() {
  const out = { headers: {}, status: 0, body: "" };
  return Object.assign(out, { setHeader(k, v) { out.headers[k] = v; }, writeHead(s) { out.status = s; }, end(b) { out.body = JSON.parse(b); } });
}
const flush = () => new Promise((r) => setTimeout(r, 10));

test("bars route validates ticker and window, passes the window to the loader and never leaks upstream detail", async () => {
  const reads = [];
  const handle = createContextApi({ loadBars: async (ticker, from, to) => { reads.push([ticker, from, to]); if (ticker === "BAD") throw new Error("PRIVATE"); return { ticker, from: iso(from), to: iso(to), timeframe: "5Min", feed: "iex", bars: [] }; } });
  const win = `from=${iso(FROM)}&to=${iso(TO)}`;
  for (const url of ["/api/v1/tickers/gme/bars", `/api/v1/tickers/GME/bars?from=${iso(FROM - 3600000)}&to=${iso(TO)}`, "/api/v1/tickers/GME/bars?from=nope", `/api/v1/tickers/GME/bars?${win}&runId=r1`]) {
    const r = reply();
    assert.equal(handle({ url, method: "GET" }, r), true);
    await flush();
    assert.equal(r.status, 400, url);
  }
  const post = reply();
  handle({ url: `/api/v1/tickers/GME/bars?${win}`, method: "POST" }, post);
  assert.equal(post.status, 405);
  assert.equal(reads.length, 0);
  const ok = reply();
  handle({ url: `/api/v1/tickers/GME/bars?${win}`, method: "GET" }, ok);
  await flush();
  assert.equal(ok.status, 200);
  assert.equal(ok.headers["X-Pumpwatch-Data-Mode"], "live");
  assert.equal(ok.body.mode, "live");
  assert.match(ok.body.notice, /Not investment advice/);
  assert.deepEqual(reads, [["GME", FROM, TO]]);
  const failed = reply();
  handle({ url: `/api/v1/tickers/BAD/bars?${win}`, method: "GET" }, failed);
  await flush();
  assert.equal(failed.status, 503);
  assert.equal(failed.headers["Retry-After"], "5");
  assert.ok(!JSON.stringify(failed.body).includes("PRIVATE"));
});

const mockBars = (path, now = TO) => { const r = reply(); serveMockApi({ url: path, method: "GET", headers: {} }, r, now); return r; };
const WIN = `from=${iso(FROM)}&to=${iso(TO)}`;

test("mock bars are an invented, labelled 5-minute series with a gap", () => {
  const r = mockBars(`/api/v1/tickers/GME/bars?${WIN}`);
  assert.equal(r.status, 200);
  assert.equal(r.headers["X-Pumpwatch-Data-Mode"], "mock");
  assert.equal(r.body.mode, "mock");
  const d = r.body.data;
  assert.equal(d.feed, "mock");
  assert.equal(d.timeframe, "5Min");
  assert.ok(d.bars.length >= 60 && d.bars.length <= 73, String(d.bars.length));
  const at = d.bars.map((b) => Date.parse(b.at));
  assert.ok(d.bars.every((b) => b.close > 0));
  assert.ok(at.every((t, i) => t >= FROM && t <= TO && (i === 0 || t > at[i - 1])));
  assert.ok(at.some((t, i) => i > 0 && t - at[i - 1] > 300000));
  assert.deepEqual(mockBars(`/api/v1/tickers/GME/bars?${WIN}`).body, r.body);
  assert.equal(mockBars(`/api/v1/tickers/ZZZ/bars?${WIN}`).status, 200);
  assert.equal(mockBars(`/api/v1/tickers/GME/bars?from=${iso(FROM - 1)}&to=${iso(TO)}`).status, 400);
});

test("browser validator accepts mock bars and rejects bad ones", async () => {
  const body = mockBars(`/api/v1/tickers/GME/bars?${WIN}`).body;
  const original = globalThis.fetch;
  const serve = (data, mode = "mock") => { globalThis.fetch = async () => new Response(JSON.stringify({ ...body, mode, data }), { headers: { "X-Pumpwatch-Data-Mode": mode } }); };
  const path = `/api/v1/tickers/GME/bars?${WIN}`;
  try {
    serve(body.data);
    assert.equal((await api.get(path)).data.bars.length, body.data.bars.length);
    const d = body.data;
    const first = d.bars[0];
    for (const bad of [
      { ...d, ticker: "AMC" }, { ...d, timeframe: "1Min" }, { ...d, from: iso(FROM - 3600000) },
      { ...d, bars: [{ ...first, close: -1 }] }, { ...d, bars: [{ ...first, close: 0 }] },
      { ...d, bars: [d.bars[1], d.bars[0]] }, { ...d, bars: [first, first] },
      { ...d, bars: [{ ...first, at: iso(FROM - 300000) }] }, { ...d, bars: [{ ...first, text: "raw" }] },
      { ...d, bars: Array.from({ length: 74 }, (_, i) => ({ at: iso(FROM + i * 1000), close: 1 })) },
    ]) {
      serve(bad);
      await assert.rejects(api.get(path), { message: "Invalid API data" });
    }
  } finally { globalThis.fetch = original; }
});

test("context routes accept a dotted ticker such as BRK.B", async () => {
  const reads = [];
  const handle = createContextApi({ loadBars: async (ticker, from, to) => { reads.push(ticker); return { ticker, from: iso(from), to: iso(to), timeframe: "5Min", feed: "iex", bars: [] }; } });
  const ok = reply();
  handle({ url: `/api/v1/tickers/BRK.B/bars?from=${iso(FROM)}&to=${iso(TO)}`, method: "GET" }, ok);
  await flush();
  assert.equal(ok.status, 200);
  assert.deepEqual(reads, ["BRK.B"]);
  for (const bad of ["BRK.", ".B", "BRK.BBB", "BRK..B"]) {
    const r = reply();
    handle({ url: `/api/v1/tickers/${bad}/bars`, method: "GET" }, r);
    await flush();
    assert.equal(r.status, 400, bad);
  }
});

test("context routes rate-limit each client before any upstream read", async () => {
  let reads = 0;
  const allowed = (() => { let n = 0; return () => ++n <= 2; })();
  const handle = createContextApi({ allowed, loadBars: async (ticker, from, to) => { reads++; return { ticker, from: iso(from), to: iso(to), timeframe: "5Min", feed: "iex", bars: [] }; } });
  const statuses = [];
  for (let i = 0; i < 3; i++) {
    const r = reply();
    handle({ url: `/api/v1/tickers/GME/bars?from=${iso(FROM)}&to=${iso(TO)}`, method: "GET", headers: { "x-forwarded-for": "1.2.3.4" } }, r);
    await flush();
    statuses.push(r.status);
  }
  assert.deepEqual(statuses, [200, 200, 429]);
  assert.equal(reads, 2);
});

test("a spent Alpaca budget refuses new reads without calling upstream", async () => {
  const { calls, fetchImpl } = upstream({ bars: [] });
  let left = 1;
  const load = loader(fetchImpl, { budget: () => left-- > 0 });
  await load("GME", FROM, TO);
  await assert.rejects(load("GME", FROM + 300000, TO + 300000), /unavailable/);
  assert.equal(calls.length, 1);
});
