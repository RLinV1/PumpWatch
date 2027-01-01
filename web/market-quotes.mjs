import { SYMBOL as tickerPattern } from "./tickers.mjs";

const ORIGIN = "https://data.alpaca.markets";
const marketDate = new Intl.DateTimeFormat("en-CA", { timeZone: "America/New_York", year: "numeric", month: "2-digit", day: "2-digit" });
const positive = (value) => Number.isFinite(value) && value > 0;
const unavailable = () => new Error("Quotes unavailable");

export const MAX_QUOTE_SYMBOLS = 30;

// Returns a sorted, de-duplicated list, or null when any symbol is invalid or the list is empty or too long.
export function parseSymbols(raw) {
  if (typeof raw !== "string") return null;
  const list = [...new Set(raw.split(","))];
  if (list.length < 1 || list.length > MAX_QUOTE_SYMBOLS || !list.every((s) => tickerPattern.test(s))) return null;
  return list.sort();
}

function sessionDate(value) {
  if (typeof value !== "string" || !Number.isFinite(Date.parse(value))) return null;
  const parts = Object.fromEntries(marketDate.formatToParts(new Date(value)).map(({ type, value: part }) => [type, part]));
  return `${parts.year}-${parts.month}-${parts.day}`;
}

// Last trade against the previous session close. Anything that cannot be derived honestly is dropped, never guessed.
function quoteFor(ticker, snapshot) {
  const trade = snapshot?.latestTrade;
  const price = positive(trade?.p) ? trade.p : null;
  const day = sessionDate(trade?.t);
  if (price === null || !day) return null;
  const barDay = sessionDate(snapshot.dailyBar?.t);
  const base = barDay === day ? snapshot.prevDailyBar?.c : barDay && barDay < day ? snapshot.dailyBar?.c : null;
  if (!positive(base)) return null;
  return { ticker, price, changePct: (price - base) / base * 100, prevClose: base, at: trade.t };
}

// Quotes are cached per symbol for 15 seconds, so overlapping watchlists share refreshes and only the symbols not
// cached cost an upstream call. Each call also needs the caller's allowance (clientBudget, keyed by client) and the
// host's (budget), so one client asking for ever new symbol sets cannot spend the Alpaca allowance shared by everyone.
export const QUOTE_TTL_MS = 15000;
const MAX_CACHED = 2000;

export function createQuotesLoader({ fetchImpl = fetch, keyId, secretKey, feed = "iex", now = Date.now, budget = () => true,
  clientBudget = () => true, maxInFlight = 16 } = {}) {
  const cache = new Map(); // symbol -> { at, quote } (quote null when the snapshot had nothing usable)
  const inFlight = new Map(); // symbol -> promise of the read that covers it
  const failedUntil = new Map(); // symbol -> time
  let reads = 0;

  async function read(symbols) {
    if (typeof keyId !== "string" || !keyId.trim() || typeof secretKey !== "string" || !secretKey.trim()
      || !["iex", "sip", "delayed_sip"].includes(feed)) throw unavailable();
    const controller = new AbortController();
    let timer;
    const deadline = new Promise((_resolve, reject) => {
      timer = setTimeout(() => { controller.abort(); reject(unavailable()); }, 5000);
    });
    const request = async () => {
      const query = new URLSearchParams({ symbols: symbols.join(","), feed });
      const response = await fetchImpl(`${ORIGIN}/v2/stocks/snapshots?${query}`, {
        headers: { "APCA-API-KEY-ID": keyId, "APCA-API-SECRET-KEY": secretKey }, signal: controller.signal, cache: "no-store",
      });
      if (!response.ok) throw unavailable();
      const snapshots = await response.json();
      if (!snapshots || typeof snapshots !== "object" || Array.isArray(snapshots)) throw unavailable();
      return snapshots;
    };
    try { return await Promise.race([request(), deadline]); }
    finally { clearTimeout(timer); controller.abort(); }
  }

  const remember = (map, key, value) => {
    map.delete(key);
    if (map.size >= MAX_CACHED) map.delete(map.keys().next().value);
    map.set(key, value);
  };

  function fetchMissing(symbols) {
    reads++;
    const pending = read(symbols).then((snapshots) => {
      const at = now();
      for (const s of symbols) { remember(cache, s, { at, quote: quoteFor(s, snapshots[s]) }); failedUntil.delete(s); }
    }, () => {
      for (const s of symbols) remember(failedUntil, s, now() + 5000);
      throw unavailable();
    }).finally(() => { reads--; for (const s of symbols) if (inFlight.get(s) === pending) inFlight.delete(s); });
    for (const s of symbols) inFlight.set(s, pending);
    return pending;
  }

  return function load(input, client) {
    const symbols = parseSymbols(Array.isArray(input) ? input.join(",") : input);
    if (!symbols) return Promise.reject(new Error("Invalid symbols"));
    const fresh = (s) => { const hit = cache.get(s); return hit && now() - hit.at < QUOTE_TTL_MS; };
    const missing = symbols.filter((s) => !fresh(s) && !inFlight.has(s));
    if (missing.some((s) => now() < (failedUntil.get(s) ?? 0))) return Promise.reject(unavailable());
    const waits = [...new Set(symbols.filter((s) => !fresh(s) && inFlight.has(s)).map((s) => inFlight.get(s)))];
    if (missing.length) {
      if (reads >= maxInFlight || !clientBudget(client)) return Promise.reject(unavailable());
      // A refusal from the shared budget must not also cost the client its own allowance.
      if (!budget()) { clientBudget.refund?.(client); return Promise.reject(unavailable()); }
      waits.push(fetchMissing(missing));
    }
    return Promise.all(waits).then(() => {
      const hits = symbols.map((s) => cache.get(s));
      if (hits.some((h) => !h)) throw unavailable();
      const oldest = Math.min(...hits.map((h) => h.at));
      return { asOf: new Date(oldest).toISOString(), feed, quotes: hits.map((h) => h.quote).filter(Boolean) };
    });
  };
}
