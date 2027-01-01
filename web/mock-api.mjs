import { parseSymbols } from "./market-quotes.mjs";
import { inTimeBounds, parseBarsWindow } from "./price-bars.mjs";
import { clientKey } from "./rate-limit.mjs";

const NOTICE = "Risk signal only. Not investment advice. Pumpwatch is a non-commercial project.";
const SYMBOLS = ["GME", "AMC", "SNDL"];
const SCORE = [74, 66, 32];
// Labelled mock forecast: size of move in percent of price, never direction.
const SWING = [{ median: 3.2, upperBand: 9.5, regime: "extreme" }, { median: 2.1, upperBand: 6.4, regime: "elevated" }, { median: 0.6, upperBand: 1.8, regime: "calm" }];
const rule = (name, feature, value, threshold, points) => ({ name, feature, value, threshold, points });
const MOCK_EVIDENCE = [
  {
    topContributors: [{ featureGroup: "social", delta: 40 }, { featureGroup: "market", delta: 35 }],
    catalyst: { found: false, items: [] },
    rules: [rule("mention surge", "mentionRatio", 12.4, 10, 35), rule("new accounts", "newAccountShare", 0.34, 0.3, 5), rule("price jump", "return", 0.18, 0.15, 35)],
  },
  {
    topContributors: [{ featureGroup: "market", delta: 45 }, { featureGroup: "social", delta: 40 }, { featureGroup: "catalyst", delta: -20 }],
    catalyst: { found: true, items: ["2.02", "5.02"] },
    rules: [rule("mention surge", "mentionRatio", 11.2, 10, 35), rule("broad chatter", "distinctAuthors", 8, 5, 5), rule("price jump", "return", 0.17, 0.15, 35), rule("volume surge", "volumeRatio", 6.5, 5, 10), rule("8-K filing", "filings24h", 1, 1, -20)],
  },
];
const iso = (time) => new Date(time).toISOString();
const MAX_STREAMS = 1000, MAX_STREAMS_PER_CLIENT = 5;
const openStreams = new Map();
let totalStreams = 0;

function mockTiming(end, hasCatalyst) {
  const point = (offset, lag) => ({ at: iso(end - offset), receivedAt: iso(end - offset + lag) });
  return {
    windowStart: iso(end - 300000),
    firstPost: point(262000, 7000),
    firstTrade: point(218000, 1000),
    latestCatalyst: hasCatalyst ? point(95000, 99000) : null,
    estimatedOrganicPosts: hasCatalyst ? 3.6 : 2.4,
    staleSources: hasCatalyst ? ["news"] : [],
  };
}

function flagsAt(now) {
  now = Math.floor(now / 30000) * 30000;
  return SYMBOLS.slice(0, 2).map((ticker, i) => ({
    id: Math.floor(now / 30000) * 10 + 2 - i,
    ticker, raisedAt: iso(now - (i * 15 + 3) * 60000), swing: SWING[i],
    evidence: {
      score: MOCK_EVIDENCE[i].rules.reduce((sum, r) => sum + r.points, 0), modelVersion: "mock-rules-v1",
      ...MOCK_EVIDENCE[i],
      timing: mockTiming(now - (i * 15 + 3) * 60000, MOCK_EVIDENCE[i].catalyst.found),
      postCount: 80 - i * 20, tradeCount: 200 + i * 100,
    },
  }));
}

// Flag history in mock mode: the two demo flags of every half hour, for the last week, with the live API's filters.
function mockFlagHistory(json, q, now, limit) {
  const ticker = q.get("ticker")?.trim().toUpperCase() || null;
  if (ticker !== null && !/^[A-Z.]{1,10}$/.test(ticker)) return json(400, null, "invalid ticker");
  const time = (k) => (q.has(k) ? Date.parse(q.get(k)) : null);
  const from = time("from"), to = time("to");
  if (Number.isNaN(from) || Number.isNaN(to) || (from !== null && to !== null && from >= to)) return json(400, null, "from must be before to");
  let beforeAt = null, beforeId = null;
  if (q.has("before")) {
    const m = /^(.{10,40}Z)_(\d{1,18})$/.exec(q.get("before"));
    beforeAt = m ? Date.parse(m[1]) : NaN;
    if (!m || Number.isNaN(beforeAt)) return json(400, null, "before must be <raisedAt>_<id> from the previous page");
    beforeId = Number(m[2]);
  }
  const out = [];
  const oldest = Math.max(now - 7 * 86400000, 3600000);
  for (let t = Math.min(now, (to ?? now) + 1800000); t >= oldest && out.length < limit; t -= 1800000) {
    for (const f of flagsAt(t)) {
      const at = Date.parse(f.raisedAt);
      if (ticker && f.ticker !== ticker) continue;
      if (from !== null && at < from) continue;
      if (to !== null && at >= to) continue;
      if (beforeAt !== null && (at > beforeAt || (at === beforeAt && f.id >= beforeId))) continue;
      if (out.length < limit) out.push(f);
    }
  }
  out.sort((a, b) => Date.parse(b.raisedAt) - Date.parse(a.raisedAt) || b.id - a.id);
  return json(200, out);
}

function timelineAt(ticker, from, to, flags) {
  const index = SYMBOLS.indexOf(ticker);
  const count = 72;
  const scores = Array.from({ length: count + 1 }, (_, i) => ({
    at: iso(from + (to - from) * i / count),
    score: Math.round(Math.max(0, Math.min(100, SCORE[index] - (1 - i / count) * 52 + Math.sin(i / 5) * (1 - i / count) * 6))),
    modelVersion: "mock-rules-v1",
  }));
  const markers = flags.filter((f) => f.ticker === ticker && Date.parse(f.raisedAt) >= from && Date.parse(f.raisedAt) <= to)
    .map((f) => ({ id: f.id, at: f.raisedAt, score: f.evidence.score }));
  for (const marker of markers) {
    const sample = scores.find((point) => point.at === marker.at);
    if (sample) sample.score = marker.score;
  }
  return { ticker, from: iso(from), to: iso(to), scores, flags: markers };
}

// Aggregate-only demo API. It never publishes to Kafka, persists records, or sends webhooks.
export function serveMockApi(request, response, now = Date.now()) {
  const url = new URL(request.url, "http://localhost");
  response.setHeader("X-Pumpwatch-Data-Mode", "mock");
  response.setHeader("X-Pumpwatch-Notice", NOTICE);
  response.setHeader("Cache-Control", "no-store");
  const json = (status, data, error) => {
    response.writeHead(status, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ notice: NOTICE, mode: "mock", ...(error ? { error } : { data }) }));
  };
  if (request.method !== "GET") { response.setHeader("Allow", "GET"); return json(405, null, "read-only API"); }
  if (url.searchParams.has("runId")) return json(400, null, "mock data cannot be mixed with replay runs");
  if (url.pathname === "/api/v1/market-movers") {
    return json(200, { asOf: iso(now), feed: "mock", rangeUniverseSize: 3,
      gainers: [{ ticker: "GME", price: 24.5, changePct: 8.2 }], losers: [{ ticker: "AMC", price: 3.7, changePct: -4.1 }],
      ranges: [{ ticker: "GME", price: 24.5, changePct: 8.2, rangePct: 12.6, volume: 123000, at: iso(now) }] });
  }
  if (url.pathname === "/api/v1/quotes") {
    const symbols = parseSymbols(url.searchParams.get("symbols"));
    if (!symbols) return json(400, null, "Invalid symbols");
    // Invented, deterministic demo prices. The client labels them MOCK.
    return json(200, { asOf: iso(now), feed: "mock", quotes: symbols.map((ticker) => {
      const seed = [...ticker].reduce((h, c) => (h * 31 + c.charCodeAt(0)) % 9973, 7);
      const fixed = { GME: [22.64, 8.2], AMC: [3.86, -4.1], SNDL: [1.81, 2.7] }[ticker];
      const prevClose = fixed?.[0] ?? Math.round((2 + (seed % 480) / 4) * 100) / 100;
      const changePct = fixed?.[1] ?? ((seed % 241) - 120) / 10;
      return { ticker, price: Math.round(prevClose * (1 + changePct / 100) * 100) / 100, changePct, prevClose, at: iso(now) };
    }) });
  }
  const context = /^\/api\/v1\/tickers\/([A-Z]{1,5}(?:\.[A-Z]{1,2})?)\/(news|sentiment)$/.exec(url.pathname);
  if (context?.[2] === "sentiment") {
    const sample = url.searchParams.get("sample") ?? "stream";
    if (!["top", "latest", "stream"].includes(sample)) return json(400, null, "Invalid sentiment sample");
    return json(200, { ticker: context[1], enabled: false, model: "mock", modelStatus: "disabled", streamConnected: false,
      asOf: iso(now), windowMinutes: sample === "stream" ? 60 : 1440, positive: 0, negative: 0, neutral: 0, total: 0, lastPostAt: null, dropped: 0, posts: [],
      ...(sample === "stream" ? {} : { sample: { sort: sample, examined: 0 } }) });
  }
  if (url.pathname === "/api/v1/news" || context?.[2] === "news") {
    const ticker = context?.[1] ?? null;
    return json(200, { asOf: iso(now), ticker, items: [{ id: `mock-${ticker ?? "market"}`, title: `${ticker ?? "Market"} demo headline (mock data)`,
      url: "https://example.com", source: "Mock news", publishedAt: iso(now - 600000), symbols: ticker ? [ticker] : [] }] });
  }
  if (url.pathname === "/api/v1/watchlist") {
    return json(200, SYMBOLS.map((ticker, i) => ({
      ticker, score: SCORE[i], modelVersion: "mock-rules-v1", windowEnd: iso(now - 60000), computedAt: iso(now), staleSources: [], swing: SWING[i],
    })));
  }
  if (url.pathname === "/api/v1/flags") {
    const limit = Number(url.searchParams.get("limit") ?? 20);
    if (!Number.isInteger(limit) || limit < 1 || limit > 100) return json(400, null, "limit must be between 1 and 100");
    const q = url.searchParams;
    if (!["ticker", "from", "to", "before"].some((k) => q.has(k))) return json(200, flagsAt(now).slice(0, limit));
    return mockFlagHistory(json, q, now, limit);
  }
  const detail = /^\/api\/v1\/flags\/(\d+)$/.exec(url.pathname);
  if (detail) {
    const id = Number(detail[1]);
    const stamp = Math.floor(id / 10) * 30000;
    if (!Number.isSafeInteger(id) || id <= 0) return json(400, null, "invalid flag id");
    if (stamp < 3600000 || stamp > now) return json(404, null, "mock flag not found");
    const flag = flagsAt(stamp).find((f) => f.id === id);
    if (!flag) return json(404, null, "mock flag not found");
    const to = Date.parse(flag.raisedAt);
    return json(200, { flag, timeline: timelineAt(flag.ticker, Math.max(0, to - 3600000), to, [flag]),
      staleSources: flag.evidence.timing.staleSources, computedAt: iso(to + 125000) });
  }
  if (url.pathname === "/api/v1/coverage") {
    // made-up demo feeds, labelled mock like every response here: no real provider is contacted
    const at = iso(now - 4000);
    return json(200, { asOf: iso(now), sources: [
      { source: "mock-trades", state: "reporting", lastReportAt: at, unhealthySince: null },
      { source: "mock-posts", state: "reporting", lastReportAt: at, unhealthySince: null },
      { source: "mock-filings", state: "delayed", lastReportAt: iso(now - 300000), unhealthySince: null },
      { source: "mock-news", state: "off", lastReportAt: null, unhealthySince: null },
    ] });
  }
  if (url.pathname === "/api/v1/outcomes/summary") {
    const days = Number(url.searchParams.get("days") ?? 90);
    if (!Number.isInteger(days) || days < 1 || days > 3650) return json(400, null, "days must be between 1 and 3650");
    // made-up demo numbers, labeled mock like every response here; real ones need live flags and their outcomes
    const band = (horizonMinutes, band, flags, dumped, fellTenPercent, medianReturn, medianPeakReturn, noTrade = 0) =>
      ({ horizonMinutes, band, flags, dumped, fellTenPercent, medianReturn, medianPeakReturn, noTrade });
    return json(200, { days, since: iso(now - days * 86400000), bands: [
      band(60, "60-79", 24, 1, 3, 0.004, 0.031), band(60, "80-99", 9, 1, 2, -0.012, 0.052),
      band(1440, "60-79", 22, 3, 6, -0.021, 0.064), band(1440, "80-99", 8, 2, 3, -0.058, 0.091),
      band(7200, "60-79", 20, 4, 7, -0.044, 0.088), band(7200, "80-99", 7, 3, 4, -0.137, 0.12, 1),
    ] });
  }
  if (url.pathname === "/api/v1/flags/stream") {
    let last = Number(request.headers["last-event-id"] ?? 0);
    if (!Number.isSafeInteger(last) || last < 0) return json(400, null, "invalid Last-Event-ID");
    const client = clientKey(request.headers["x-forwarded-for"] ?? request.socket.remoteAddress);
    const mine = openStreams.get(client) ?? 0;
    if (mine >= MAX_STREAMS_PER_CLIENT || totalStreams >= MAX_STREAMS) return json(503, null, "too many open streams");
    openStreams.set(client, mine + 1);
    totalStreams++;
    response.writeHead(200, { "Content-Type": "text/event-stream", Connection: "keep-alive", "X-Accel-Buffering": "no" });
    const send = (time) => {
      response.write(": mock stream\n\n");
      for (const flag of flagsAt(time).reverse()) {
        if (flag.id <= last) continue;
        response.write(`id: ${flag.id}\nevent: flag\ndata: ${JSON.stringify({ notice: NOTICE, mode: "mock", data: flag })}\n\n`);
        last = flag.id;
      }
    };
    send(now);
    const started = Date.now();
    const timer = setInterval(() => send(now + Date.now() - started), 15000);
    response.once("close", () => {
      clearInterval(timer);
      totalStreams--;
      const left = openStreams.get(client) - 1;
      if (left) openStreams.set(client, left); else openStreams.delete(client);
    });
    return;
  }
  const barsRoute = /^\/api\/v1\/tickers\/([A-Z]{1,5}(?:\.[A-Z]{1,2})?)\/bars$/.exec(url.pathname);
  if (barsRoute) {
    const window = parseBarsWindow(url.searchParams, now);
    if (!window) return json(400, null, "invalid time range (maximum 6 hours)");
    const ticker = barsRoute[1];
    const seed = [...ticker].reduce((h, c) => (h * 31 + c.charCodeAt(0)) % 9973, 7);
    const base = { GME: 24.5, AMC: 3.7, SNDL: 1.86 }[ticker] ?? Math.round((2 + (seed % 480) / 4) * 100) / 100;
    const first = Math.ceil(window.from / 300000);
    const bars = [];
    for (let mark = first, i = 0; mark * 300000 <= window.to; mark++, i++) {
      if (i >= 30 && i <= 32) continue;
      const close = base * (1 + 0.02 * Math.sin(i / 6 + seed) + 0.005 * Math.sin(i * 1.7));
      bars.push({ at: iso(mark * 300000), close: close < 1 ? Math.round(close * 10000) / 10000 : Math.round(close * 100) / 100 });
    }
    return json(200, { ticker, from: iso(window.from), to: iso(window.to), timeframe: "5Min", feed: "mock", bars });
  }
  const match = /^\/api\/v1\/tickers\/([A-Z]{1,5})\/timeline$/.exec(url.pathname);
  if (match) {
    const ticker = match[1];
    const index = SYMBOLS.indexOf(ticker);
    if (index < 0) return json(404, null, "ticker not in mock watchlist");
    const to = url.searchParams.has("to") ? Date.parse(url.searchParams.get("to")) : now;
    const from = url.searchParams.has("from") ? Date.parse(url.searchParams.get("from")) : to - 21600000;
    if (!Number.isFinite(from) || !Number.isFinite(to) || from >= to || to - from > 172800000 || !inTimeBounds(from, to, now))
      return json(400, null, "invalid time range (maximum 48 hours, between 1970 and tomorrow)");
    return json(200, timelineAt(ticker, from, to, flagsAt(now)));
  }
  return json(404, null, "unknown endpoint");
}
