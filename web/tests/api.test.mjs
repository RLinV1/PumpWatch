import assert from "node:assert/strict";
import { afterEach, test } from "node:test";
import * as api from "../lib/api.ts";

const originalFetch = globalThis.fetch;
afterEach(() => { globalThis.fetch = originalFetch; });

const score = { ticker: "GME", score: 74, modelVersion: "rules-v1", windowEnd: "2026-10-28T18:00:00Z", computedAt: "2026-10-28T18:00:01Z", staleSources: [] };
const flag = { id: 7, ticker: "GME", raisedAt: "2026-10-28T18:00:00Z", evidence: { score: 74, modelVersion: "rules-v1", topContributors: [{ featureGroup: "social", delta: 30 }], postCount: 80, tradeCount: 200, catalyst: { found: false, items: [] } } };
const timeline = { ticker: "GME", from: "2026-10-28T12:00:00Z", to: "2026-10-28T18:00:00Z", scores: [{ at: "2026-10-28T18:00:00Z", score: 74, modelVersion: "rules-v1" }], flags: [{ id: 7, at: "2026-10-28T18:00:00Z", score: 74 }] };

function serve(scores = [score], flags = [flag], history = timeline) {
  globalThis.fetch = async (url) => {
    assert.ok(String(url).startsWith("/api/v1/"), "browser API calls must use the same-origin proxy");
    assert.ok(!String(url).includes("runId"), "landing data must stay in the live run");
    const data = String(url).includes("watchlist") ? scores : String(url).includes("/timeline") ? history : flags;
    return Response.json({ notice: api.NOTICE, data });
  };
}

test("loads a real flag and its ticker history through the same-origin API", async () => {
  serve();
  const data = await api.loadLandingData();
  assert.equal(data.ticker, "GME");
  assert.equal(data.score.score, 74);
  assert.deepEqual(data.flags, [flag]);
  assert.deepEqual(data.timeline, timeline);
});

test("a dotted ticker such as BRK.B gets its live timeline", async () => {
  const brk = { ...timeline, ticker: "BRK.B" };
  serve([{ ...score, ticker: "BRK.B" }], [{ ...flag, ticker: "BRK.B" }], brk);
  const data = await api.loadLandingData();
  assert.equal(data.ticker, "BRK.B");
  assert.deepEqual(data.timeline, brk);
});

test("a quiet watchlist remains live with no invented flags", async () => {
  serve([score], []);
  const data = await api.loadLandingData();
  assert.equal(data.ticker, "GME");
  assert.deepEqual(data.flags, []);
});

test("a late-arriving older flag cannot displace the newest event", async () => {
  const older = { ...flag, id: 10, ticker: "AMC", raisedAt: "2026-10-28T17:00:00Z" };
  serve([score], [{ ...flag, id: 9 }, older]);
  const data = await api.loadLandingData();
  assert.equal(data?.ticker, "GME");
  assert.equal(data.flags[0].id, 9);
});

test("the history request shares the snapshot deadline", async () => {
  const keepAlive = setTimeout(() => {}, 200);
  serve();
  const firstFetch = globalThis.fetch;
  globalThis.fetch = (url, options) => String(url).includes("timeline")
    ? new Promise((_resolve, reject) => options.signal.addEventListener("abort", () => reject(options.signal.reason), { once: true }))
    : firstFetch(url, options);
  try { assert.equal(await api.loadLandingData(20), null); }
  finally { clearTimeout(keepAlive); }
});

test("a recent flag remains visible before a watchlist score exists", async () => {
  serve([], [flag]);
  const data = await api.loadLandingData();
  assert.equal(data.ticker, "GME");
  assert.equal(data.score, null);
  assert.equal(data.flags[0].evidence.postCount, 80);
});

test("empty live data preserves the simulated fallback", async () => {
  serve([], []);
  assert.equal(await api.loadLandingData(), null);
});

test("an unavailable API preserves the simulated fallback", async () => {
  globalThis.fetch = async () => new Response(null, { status: 503 });
  assert.equal(await api.loadLandingData(), null);
});

test("malformed data cannot be labeled live", async () => {
  for (const scores of [null, [{ ...score, score: 101 }], [{ ...score, ticker: "../replay" }], [{ ...score, staleSources: null }]]) {
    serve(scores, []);
    assert.equal(await api.loadLandingData(), null);
  }
  serve([score], [flag], { ...timeline, ticker: "AMC" });
  assert.equal(await api.loadLandingData(), null);
});

test("the deadline covers a stalled API request", async () => {
  globalThis.fetch = (_url, { signal }) => new Promise((_resolve, reject) => {
    signal.addEventListener("abort", () => reject(signal.reason), { once: true });
  });
  assert.equal(await api.loadLandingData(10), null);
});

test("unmount cancellation aborts pending requests", async () => {
  globalThis.fetch = (_url, { signal }) => new Promise((_resolve, reject) => {
    signal.addEventListener("abort", () => reject(signal.reason), { once: true });
  });
  const controller = new AbortController();
  const loading = api.loadLandingData(2500, controller.signal);
  controller.abort();
  assert.equal(await loading, null);
});

test("mock mode is carried through the complete landing snapshot", async () => {
  serve();
  const firstFetch = globalThis.fetch;
  globalThis.fetch = async (...args) => {
    const response = await firstFetch(...args);
    response.headers.set("X-Pumpwatch-Data-Mode", "mock");
    return response;
  };
  assert.equal((await api.loadLandingData()).mode, "mock");
});

test("mock and live responses cannot be combined into one snapshot", async () => {
  serve();
  const firstFetch = globalThis.fetch;
  globalThis.fetch = async (url, options) => {
    const response = await firstFetch(url, options);
    response.headers.set("X-Pumpwatch-Data-Mode", String(url).includes("timeline") ? "live" : "mock");
    return response;
  };
  assert.equal(await api.loadLandingData(), null);
});

test("flag feeds sort by event time even when older flags arrive later", () => {
  const older = { ...flag, id: 10, raisedAt: "2026-10-28T17:00:00Z" };
  assert.deepEqual([older, flag].sort(api.compareFlags).map((f) => f.id), [7, 10]);
});

test("malformed stream events are ignored without losing valid flags", () => {
  for (const value of ["broken", "{}", '{"data":null}', JSON.stringify({ data: { ...flag, evidence: {} } })])
    assert.equal(api.parseFlagEvent(value), null);
  assert.deepEqual(api.parseFlagEvent(JSON.stringify({ data: flag })), flag);
});

test("dashboard reads reject malformed public data before it reaches React", async () => {
  for (const [path, data] of [
    ["/api/v1/watchlist", { ticker: "GME" }],
    ["/api/v1/watchlist", [{ ...score, staleSources: null }]],
    ["/api/v1/flags?limit=20", [{ ...flag, evidence: { ...flag.evidence, postCount: "bad" } }]],
    ["/api/v1/tickers/GME/timeline", { ...timeline, ticker: "AMC" }],
    ["/api/v1/tickers/GME/timeline", { ...timeline, scores: [{ ...timeline.scores[0], score: 101 }] }],
    ["/api/v1/tickers/GME/timeline", { ...timeline, scores: [{ ...timeline.scores[0], at: "2026-10-28T19:00:00Z" }] }],
    ["/api/v1/tickers/GME/timeline", { ...timeline, scores: [{ ...timeline.scores[0], at: "2026-10-28T17:00:00Z" }, { ...timeline.scores[0], at: "2026-10-28T16:00:00Z" }] }],
  ]) {
    globalThis.fetch = async () => Response.json({ notice: api.NOTICE, data });
    await assert.rejects(api.get(path), /Invalid API data/, path);
  }
});

test("valid zero scores and empty history remain usable", async () => {
  serve([{ ...score, score: 0 }], [], { ...timeline, scores: [], flags: [] });
  const data = await api.loadLandingData();
  assert.equal(data.score.score, 0);
  assert.deepEqual(data.timeline.scores, []);
});

test("a response cannot label an explicitly mock body as live", async () => {
  globalThis.fetch = async () => Response.json({ notice: api.NOTICE, mode: "mock", data: [score] }, { headers: { "X-Pumpwatch-Data-Mode": "live" } });
  await assert.rejects(api.get("/api/v1/watchlist"), /data mode/);
});

test("the public sentiment contract rejects impossible irony totals and unsafe headline labels", async () => {
  const data = { ticker: "GME", enabled: true, model: "FinTwitBERT", modelStatus: "ready", streamConnected: true,
    asOf: "2026-11-06T12:00:00Z", windowMinutes: 60, positive: 1, negative: 0, neutral: 0, total: 1, lastPostAt: null, dropped: 0, irony: 2 };
  globalThis.fetch = async () => Response.json({ notice: api.NOTICE, data });
  await assert.rejects(api.get("/api/v1/tickers/GME/sentiment"), /Invalid API data/);
  globalThis.fetch = async () => Response.json({ notice: api.NOTICE, data: { ...data, irony: 1 } });
  assert.equal((await api.get("/api/v1/tickers/GME/sentiment")).data.irony, 1);
  globalThis.fetch = async () => Response.json({ notice: api.NOTICE, data: { ticker: "GME", asOf: data.asOf,
    items: [{ id: "1", title: "Synthetic headline", url: "https://example.com", source: "synthetic", publishedAt: data.asOf, symbols: ["GME"], sentiment: "guaranteed profit" }] } });
  await assert.rejects(api.get("/api/v1/tickers/GME/news"), /Invalid API data/);
});

test("sentiment post snippets must be short, bsky-linked and capped per tone", async () => {
  const post = { text: "Synthetic $GME snippet", label: "negative", irony: false, createdAt: "2026-11-06T11:00:00Z",
    url: "https://bsky.app/profile/did:plc:abc/post/xyz" };
  const data = { ticker: "GME", enabled: true, model: "FinTwitBERT", modelStatus: "ready", streamConnected: true,
    asOf: "2026-11-06T12:00:00Z", windowMinutes: 1440, positive: 0, negative: 1, neutral: 0, total: 1, lastPostAt: null, dropped: 0, posts: [post] };
  const reply = (d) => { globalThis.fetch = async () => Response.json({ notice: api.NOTICE, data: d }); };
  reply(data);
  assert.equal((await api.get("/api/v1/tickers/GME/sentiment")).data.posts[0].text, post.text);
  for (const bad of [{ ...post, url: "https://evil.example/post" }, { ...post, text: "x".repeat(141) }]) {
    reply({ ...data, posts: [bad] });
    await assert.rejects(api.get("/api/v1/tickers/GME/sentiment"), /Invalid API data/);
  }
  reply({ ...data, posts: Array(6).fill(post) });
  await assert.rejects(api.get("/api/v1/tickers/GME/sentiment"), /Invalid API data/);
});

test("a caller cancellation signal does not disable the request deadline", async () => {
  const controller = new AbortController();
  let timer;
  globalThis.fetch = (_url, { signal }) => new Promise((_resolve, reject) => signal.addEventListener("abort", () => reject(signal.reason), { once: true }));
  try {
    const outcome = await Promise.race([
      api.get("/api/v1/watchlist", 10, controller.signal).then(() => "resolved", (error) => error.name),
      new Promise((resolve) => { timer = setTimeout(() => resolve("missed deadline"), 80); }),
    ]);
    assert.equal(outcome, "TimeoutError");
  } finally { controller.abort(); clearTimeout(timer); }
});


test("the assistant sends the flag context only when there is one", async () => {
  const bodies = [];
  globalThis.fetch = async (_url, init) => {
    bodies.push(JSON.parse(init.body));
    return Response.json({ notice: api.NOTICE, data: { answer: "ok", toolsUsed: [], sources: [], llm: "mock", dataMode: "mock", note: "" } });
  };
  await api.askAssistant("Why is GME flagged?", new AbortController().signal, "GME score 74");
  await api.askAssistant("What is a pump?", new AbortController().signal);
  assert.deepEqual(bodies, [{ question: "Why is GME flagged?", context: "GME score 74" }, { question: "What is a pump?" }]);
});

test("swing is optional and validated: finite, non-negative, band at least median, known regime", () => {
  const ok = { median: 1.5, upperBand: 4, regime: "elevated" };
  for (const w of [undefined, null, ok, { ...ok, upperBand: 1.5 }, { ...ok, regime: "CALM" }]) assert.equal(api.validSwing(w), true);
  for (const w of [{ ...ok, median: -1 }, { ...ok, upperBand: 1 }, { ...ok, median: Infinity, upperBand: Infinity },
    { ...ok, median: "1" }, { ...ok, regime: "wild" }, { median: 1, upperBand: 2 }, "calm"]) assert.equal(api.validSwing(w), false);
});

test("the landing score carries swing through, and a bad swing rejects the score", async () => {
  const swing = { median: 1.5, upperBand: 4, regime: "calm" };
  serve([{ ...score, swing }]);
  assert.deepEqual((await api.loadLandingData()).score.swing, swing);
  serve([{ ...score, swing: { ...swing, upperBand: 0.1 } }]);
  assert.notEqual((await api.loadLandingData())?.score?.swing?.upperBand, 0.1);
});

test("fired rules are optional and must be named with finite numbers", () => {
  const rule = { name: "mention surge", feature: "mentionRatio", value: 12.4, threshold: 10, points: 35 };
  const event = (rules) => JSON.stringify({ data: { ...flag, evidence: { ...flag.evidence, rules } } });
  assert.deepEqual(api.parseFlagEvent(event([rule])).evidence.rules, [rule]);
  assert.deepEqual(api.parseFlagEvent(event([])).evidence.rules, []);
  assert.equal(api.parseFlagEvent(JSON.stringify({ data: flag })).evidence.rules, undefined);
  for (const bad of [{ ...rule, value: null }, { ...rule, threshold: "10" }, { ...rule, points: Infinity }, { ...rule, name: "" }, { ...rule, name: "  " }, { ...rule, feature: " " }, { ...rule, feature: 3 }, null, "rule"])
    assert.equal(api.parseFlagEvent(event([bad])), null);
  assert.equal(api.parseFlagEvent(event(rule)), null);
  const overflow = JSON.stringify({ data: { ...flag, evidence: { ...flag.evidence, rules: [rule] } } }).replace('"points":35', '"points":1e999');
  assert.ok(overflow.includes("1e999"));
  assert.equal(api.parseFlagEvent(overflow), null);
  assert.equal(api.parseFlagEvent(event(Array(21).fill(rule))), null);
});

test("the track record contract accepts real bands and rejects impossible counts", async () => {
  const band = { horizonMinutes: 7200, band: "60-79", flags: 20, dumped: 4, fellTenPercent: 7, medianReturn: -0.04, medianPeakReturn: 0.09, noTrade: 0 };
  const good = { days: 90, since: "2026-09-26T00:00:00Z", bands: [band] };
  globalThis.fetch = async () => Response.json({ notice: api.NOTICE, data: good });
  assert.deepEqual((await api.get("/api/v1/outcomes/summary?days=90")).data, good);
  for (const data of [{ ...good, bands: [{ ...band, dumped: 21 }] }, { ...good, bands: [{ ...band, horizonMinutes: 45 }] },
    { ...good, bands: [{ ...band, band: "0-59" }] }, { ...good, days: 0 }, { ...good, bands: [{ ...band, medianReturn: -2 }] }]) {
    globalThis.fetch = async () => Response.json({ notice: api.NOTICE, data });
    await assert.rejects(api.get("/api/v1/outcomes/summary?days=90"), /Invalid API data/);
  }
});

test("every dashboard time is New York time and says so", () => {
  // 15:04:05 UTC on a January day is 10:04:05 in New York (EST); in July it is 11:04:05 (EDT)
  assert.equal(api.clock("2026-01-06T15:04:05Z"), "10:04:05 ET");
  assert.equal(api.clock("2026-07-06T15:04:05Z"), "11:04:05 ET");
  assert.equal(api.clock("2026-01-06T15:04:05Z", false), "10:04:05");
  assert.equal(api.clockShort("2026-01-06T15:04:05Z"), "10:04 ET");
  assert.match(api.stamp("2026-01-06T15:04:05Z"), /^Jan 6, 2026, 10:04:05\s?AM ET$/);
});

test("coverage data is checked field by field", () => {
  const good = { asOf: "2026-01-06T15:00:00Z", sources: [{ source: "alpaca", state: "reporting", lastReportAt: "2026-01-06T14:59:58Z", unhealthySince: null }] };
  assert.ok(api.validCoverage(good));
  assert.ok(!api.validCoverage({ ...good, sources: [{ ...good.sources[0], state: "great" }] }));
  assert.ok(!api.validCoverage({ ...good, sources: [{ ...good.sources[0], apiKey: "x" }] }));
  assert.ok(!api.validCoverage({ ...good, sources: [{ ...good.sources[0], source: "Bad Name" }] }));
});
