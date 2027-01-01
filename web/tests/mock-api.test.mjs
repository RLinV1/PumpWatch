import { listenLoopback } from "./http-server.mjs";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { after, before, test } from "node:test";
import { serveMockApi } from "../mock-api.mjs";
import { parseFlagEvent, validOutcomeSummary } from "../lib/api.ts";
import { itemLabel } from "../lib/sec-items.ts";

let server;
let base;
const now = Date.parse("2026-10-28T18:00:00Z");
before(async () => {
  server = createServer((request, response) => serveMockApi(request, response, now));
  await listenLoopback(server);
  base = `http://127.0.0.1:${server.address().port}`;
});
after(async () => { server.closeAllConnections(); await new Promise((resolve) => server.close(resolve)); });

test("mock watchlist provides current aggregate data labeled mock", async () => {
  const response = await fetch(`${base}/api/v1/watchlist`);
  assert.equal(response.status, 200);
  assert.equal(response.headers.get("x-pumpwatch-data-mode"), "mock");
  const body = await response.json();
  assert.equal(body.mode, "mock");
  assert.equal(body.data.length, 3);
  assert.ok(body.notice.includes("Not investment advice"));
  assert.equal(body.data[0].ticker, "GME");
  assert.equal(body.data[0].computedAt, "2026-10-28T18:00:00.000Z");
  assert.ok(!JSON.stringify(body).match(/author|rawText|postText/));
});

test("mock sentiment keeps top and latest samples disabled and rejects invalid filters", async () => {
  for (const sample of ["top", "latest"]) {
    const response = await fetch(`${base}/api/v1/tickers/AMC/sentiment?sample=${sample}`);
    const body = await response.json();
    assert.equal(body.mode, "mock");
    assert.equal(body.data.enabled, false);
    assert.equal(body.data.total, 0);
    assert.equal(body.data.windowMinutes, 1440);
    assert.deepEqual(body.data.sample, { sort: sample, examined: 0 });
    assert.deepEqual(body.data.posts, []);
  }
  assert.equal((await fetch(`${base}/api/v1/tickers/AMC/sentiment?sample=invalid`)).status, 400);
});

test("mock flags respect limits and share the ticker timeline time axis", async () => {
  const flags = await (await fetch(`${base}/api/v1/flags?limit=1`)).json();
  assert.equal(flags.data.length, 1);
  const flag = flags.data[0];
  const history = await (await fetch(`${base}/api/v1/tickers/${flag.ticker}/timeline`)).json();
  assert.equal(history.mode, "mock");
  assert.equal(history.data.scores.length, 73);
  assert.ok(history.data.flags.some((point) => point.id === flag.id && point.at === flag.raisedAt));
  assert.ok(history.data.scores.every((point) => point.score >= 0 && point.score <= 100));
  assert.equal(history.data.to, "2026-10-28T18:00:00.000Z");
});

test("an exact mock flag link retains the recorded flag and its time axis", async () => {
  const { data: [flag] } = await (await fetch(`${base}/api/v1/flags?limit=1`)).json();
  const response = await fetch(`${base}/api/v1/flags/${flag.id}`);
  assert.equal(response.status, 200);
  const { data, mode } = await response.json();
  assert.equal(mode, "mock");
  assert.deepEqual(data.flag, flag);
  assert.equal(data.timeline.to, flag.raisedAt);
  assert.equal(data.timeline.scores.at(-1).score, flag.evidence.score);
  assert.deepEqual(data.timeline.flags, [{ id: flag.id, at: flag.raisedAt, score: flag.evidence.score }]);
  assert.deepEqual(data.staleSources, []);
  assert.ok(Date.parse(data.computedAt) > Date.parse(flag.raisedAt));
  const legacy = structuredClone(flag);
  delete legacy.evidence.timing;
  assert.deepEqual(parseFlagEvent(JSON.stringify({ data: legacy })), legacy);
  flag.evidence.timing.firstPost.at = "bad-time";
  assert.equal(parseFlagEvent(JSON.stringify({ data: flag })), null);
  const second = await (await fetch(`${base}/api/v1/flags/${flag.id - 1}`)).json();
  assert.deepEqual(second.data.staleSources, ["news"]);
  assert.ok(Date.parse(second.data.flag.evidence.timing.latestCatalyst.receivedAt) > Date.parse(second.data.flag.raisedAt));
  assert.equal((await fetch(`${base}/api/v1/flags/${flag.id + 100}`)).status, 404);
});

test("mock API rejects writes, invalid ranges, unknown symbols and replay mixing", async () => {
  for (const [path, options, status] of [
    ["/watchlist", { method: "POST" }, 405],
    ["/flags?limit=0", {}, 400],
    ["/tickers/ZZZZZ/timeline", {}, 404],
    ["/tickers/GME/timeline?from=bad", {}, 400],
    // the earliest valid Date: its default start is out of range, which used to throw and stop the server
    ["/tickers/GME/timeline?to=-271821-04-20T00:00:00.000Z", {}, 400],
    ["/tickers/GME/bars?to=-271821-04-20T00:00:00.000Z", {}, 400],
    ["/tickers/GME/timeline?to=9999-01-01T00:00:00Z", {}, 400],
    ["/watchlist?runId=live", {}, 400],
  ]) assert.equal((await fetch(`${base}/api/v1${path}`, options)).status, status);
});

test("mock SSE sends labeled aggregate flags and supports event-id resume", async () => {
  const response = await fetch(`${base}/api/v1/flags/stream`);
  assert.equal(response.headers.get("content-type"), "text/event-stream");
  const reader = response.body.getReader();
  try {
    const chunk = new TextDecoder().decode((await reader.read()).value);
    assert.ok(chunk.includes("event: flag"));
    assert.ok(chunk.includes('"mode":"mock"'));
    const ids = [...chunk.matchAll(/id: (\d+)/g)].map((match) => Number(match[1]));
    const resumed = await fetch(`${base}/api/v1/flags/stream`, { headers: { "Last-Event-ID": String(Math.max(...ids)) } });
    const resumedReader = resumed.body.getReader();
    try { assert.ok(!new TextDecoder().decode((await resumedReader.read()).value).includes("event: flag")); }
    finally { await resumedReader.cancel(); }
  } finally { await reader.cancel(); }
});

test("mock SSE caps open streams per client like the API", async () => {
  const readers = [];
  try {
    for (let i = 0; i < 5; i++) {
      const response = await fetch(`${base}/api/v1/flags/stream`);
      assert.equal(response.status, 200);
      readers.push(response.body.getReader());
      await readers.at(-1).read();
    }
    const refused = await fetch(`${base}/api/v1/flags/stream`);
    assert.equal(refused.status, 503);
    assert.equal((await refused.json()).error, "too many open streams");
    await readers.pop().cancel();
    let reopened;
    for (let i = 0; i < 50 && reopened?.status !== 200; i++) {
      await reopened?.body?.cancel();
      await new Promise((resolve) => setTimeout(resolve, 20));
      reopened = await fetch(`${base}/api/v1/flags/stream`);
    }
    assert.equal(reopened.status, 200);
    readers.push(reopened.body.getReader());
  } finally { await Promise.all(readers.map((reader) => reader.cancel())); }
});

test("mock scores and flags carry a valid mock swing", async () => {
  const { validSwing } = await import("../lib/api.ts");
  const scores = (await (await fetch(`${base}/api/v1/watchlist`)).json()).data;
  const flags = (await (await fetch(`${base}/api/v1/flags`)).json()).data;
  for (const row of [...scores, ...flags]) assert.ok(row.swing && validSwing(row.swing));
});

test("mock flags carry labelled mock rules that add up to the flag score", async () => {
  const flags = (await (await fetch(`${base}/api/v1/flags`)).json()).data;
  assert.deepEqual(flags.map((f) => [f.ticker, f.evidence.score]), [["GME", 75], ["AMC", 65]]);
  for (const f of flags) {
    assert.equal(f.evidence.modelVersion, "mock-rules-v1");
    assert.ok(f.evidence.rules.length > 0);
    assert.equal(f.evidence.rules.reduce((s, r) => s + r.points, 0), f.evidence.score);
    assert.deepEqual(parseFlagEvent(JSON.stringify({ data: f })), f);
  }
  const amc = flags[1].evidence;
  assert.deepEqual(amc.catalyst, { found: true, items: ["2.02", "5.02"] });
  assert.ok(amc.catalyst.items.every((code) => itemLabel(code) !== code));
  assert.ok(amc.rules.some((r) => r.name === "8-K filing" && r.points === -20));
  const watchlist = (await (await fetch(`${base}/api/v1/watchlist`)).json()).data;
  assert.deepEqual(watchlist.map((s) => s.score), [74, 66, 32]);
});

test("mock context routes accept a dotted ticker such as BRK.B", async () => {
  const bars = await fetch(`${base}/api/v1/tickers/BRK.B/bars`);
  assert.equal(bars.status, 200);
  assert.equal((await bars.json()).data.ticker, "BRK.B");
  assert.equal((await fetch(`${base}/api/v1/tickers/BRK.BBB/bars`)).status, 404);
});

test("mock track record is labeled mock, validates, and checks its days", async () => {
  const response = await fetch(`${base}/api/v1/outcomes/summary?days=30`);
  assert.equal(response.status, 200);
  const body = await response.json();
  assert.equal(body.mode, "mock");
  assert.equal(body.data.days, 30);
  assert.ok(validOutcomeSummary(body.data));
  assert.ok(body.data.bands.some((b) => b.horizonMinutes === 7200));
  assert.equal((await fetch(`${base}/api/v1/outcomes/summary?days=0`)).status, 400);
});

test("mock flag history filters by ticker and pages with a cursor", async () => {
  const page = async (q) => (await (await fetch(`${base}/api/v1/flags?${q}`)).json()).data;
  const first = await page("ticker=gme&limit=3");
  assert.equal(first.length, 3);
  assert.ok(first.every((f) => f.ticker === "GME"));
  const last = first.at(-1);
  const next = await page(`ticker=GME&limit=3&before=${last.raisedAt}_${last.id}`);
  assert.equal(next.length, 3);
  assert.ok(Date.parse(next[0].raisedAt) < Date.parse(last.raisedAt));
  assert.equal(new Set([...first, ...next].map((f) => f.id)).size, 6);
  const day = await page("from=2026-10-27T00:00:00Z&to=2026-10-27T06:00:00Z&limit=100");
  assert.ok(day.length > 0 && day.every((f) => f.raisedAt >= "2026-10-27T00:00:00" && f.raisedAt < "2026-10-27T06:00:00"));
  assert.equal((await fetch(`${base}/api/v1/flags?before=nope`)).status, 400);
  assert.equal((await fetch(`${base}/api/v1/flags?ticker=G%20M`)).status, 400);
});

test("mock coverage lists only labelled mock feeds with the documented fields", async () => {
  const response = await fetch(`${base}/api/v1/coverage`);
  assert.equal(response.headers.get("x-pumpwatch-data-mode"), "mock");
  const body = await response.json();
  const { validCoverage } = await import("../lib/api.ts");
  assert.ok(validCoverage(body.data));
  assert.ok(body.data.sources.every((s) => s.source.startsWith("mock-")));
  assert.ok(body.data.sources.some((s) => s.state === "reporting") && body.data.sources.some((s) => s.state === "delayed"));
});
