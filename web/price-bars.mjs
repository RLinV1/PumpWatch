import { SYMBOL as tickerPattern } from "./tickers.mjs";

const ORIGIN = "https://data.alpaca.markets";
const unavailable = () => new Error("Price bars unavailable");
const invalid = () => new Error("Invalid bars request");
const BUCKET_MS = 300000;

export const MAX_BARS_WINDOW_MS = 21600000;
const DAY_MS = 86400000;

// Same bounds as the Java API: from 1970 to tomorrow. A year like -271821 still parses, but turning it back
// into an ISO string throws, and in mock mode that would happen inside the request handler.
export function inTimeBounds(from, to, now) {
  return from >= 0 && to <= now + DAY_MS;
}

export function parseBarsWindow(params, now) {
  const rawTo = params.get("to");
  const rawFrom = params.get("from");
  const to = rawTo === null ? now : Date.parse(rawTo);
  const from = rawFrom === null ? to - MAX_BARS_WINDOW_MS : Date.parse(rawFrom);
  if (!Number.isFinite(from) || !Number.isFinite(to) || from >= to || to - from > MAX_BARS_WINDOW_MS
    || !inTimeBounds(from, to, now)) return null;
  return { from, to };
}

function toBars(list, from, to) {
  return list
    .filter((bar) => {
      const at = Date.parse(bar?.t);
      return Number.isFinite(bar?.c) && bar.c > 0 && Number.isFinite(at) && at >= from && at <= to;
    })
    .map((bar) => ({ at: bar.t, close: bar.c }))
    .sort((a, b) => Date.parse(a.at) - Date.parse(b.at));
}

export function createBarsLoader({ fetchImpl = fetch, keyId, secretKey, feed = "iex", now = Date.now, budget = () => true,
  clientBudget = () => true, maxInFlight = 16 } = {}) {
  const cache = new Map();
  const inFlight = new Map();
  const failedUntil = new Map();

  async function read(ticker, from, to) {
    if (typeof keyId !== "string" || !keyId.trim() || typeof secretKey !== "string" || !secretKey.trim()
      || !["iex", "sip", "delayed_sip"].includes(feed)) throw unavailable();
    const controller = new AbortController();
    let timer;
    const deadline = new Promise((_resolve, reject) => {
      timer = setTimeout(() => { controller.abort(); reject(unavailable()); }, 5000);
    });
    const request = async () => {
      const query = new URLSearchParams({ timeframe: "5Min", start: new Date(from).toISOString(), end: new Date(to).toISOString(), feed, limit: "100" });
      const response = await fetchImpl(`${ORIGIN}/v2/stocks/${ticker}/bars?${query}`, {
        headers: { "APCA-API-KEY-ID": keyId, "APCA-API-SECRET-KEY": secretKey }, signal: controller.signal, cache: "no-store",
      });
      if (!response.ok) throw unavailable();
      const body = await response.json();
      if (!body || typeof body !== "object" || Array.isArray(body)) throw unavailable();
      if (body.bars !== null && !Array.isArray(body.bars)) throw unavailable();
      if (body.next_page_token !== undefined && body.next_page_token !== null && body.next_page_token !== "") throw unavailable();
      return {
        ticker, from: new Date(from).toISOString(), to: new Date(to).toISOString(), timeframe: "5Min", feed,
        bars: toBars(body.bars ?? [], from, to),
      };
    };
    try { return await Promise.race([request(), deadline]); }
    finally { clearTimeout(timer); controller.abort(); }
  }

  return function load(ticker, from, to, client) {
    if (typeof ticker !== "string" || !tickerPattern.test(ticker) || !Number.isFinite(from) || !Number.isFinite(to)
      || from >= to || to - from > MAX_BARS_WINDOW_MS) return Promise.reject(invalid());
    const key = `${ticker}:${Math.floor(from / BUCKET_MS)}:${Math.floor(to / BUCKET_MS)}`;
    const hit = cache.get(key);
    if (hit && now() - hit.at < 60000) return Promise.resolve(hit.data);
    if (inFlight.has(key)) return inFlight.get(key);
    if (now() < (failedUntil.get(key) ?? 0)) return Promise.reject(unavailable());
    if (inFlight.size >= maxInFlight || !clientBudget(client)) return Promise.reject(unavailable());
    // A refusal from the shared budget must not also cost the client its own allowance.
    if (!budget()) { clientBudget.refund?.(client); return Promise.reject(unavailable()); }
    const pending = read(ticker, from, to).then((data) => {
      if (cache.size >= 50) cache.delete(cache.keys().next().value);
      cache.set(key, { at: now(), data });
      failedUntil.delete(key);
      return data;
    }, () => {
      if (failedUntil.size >= 50) failedUntil.delete(failedUntil.keys().next().value);
      failedUntil.set(key, now() + 5000);
      throw unavailable();
    }).finally(() => { inFlight.delete(key); });
    inFlight.set(key, pending);
    return pending;
  };
}
