// Read API client. Every body is { notice, data }; no field carries post text or author names.
export const API_URL = "";

export const NOTICE = "Risk signal only. Not investment advice. Pumpwatch is a non-commercial project.";

// Size of a possible next-hour move in percent of price, never a direction. regime arrives lowercase from the API.
export type Swing = { median: number; upperBand: number; regime: "calm" | "elevated" | "extreme" };
export type Score = {
  ticker: string;
  score: number;
  modelVersion: string;
  windowEnd: string;
  computedAt: string;
  staleSources: string[];
  swing?: Swing | null;
};
export type Contributor = { featureGroup: string; delta: number };
export type Observation = { at: string; receivedAt: string | null };
export type FlagTiming = {
  windowStart: string;
  firstPost: Observation | null;
  firstTrade: Observation | null;
  latestCatalyst: Observation | null;
  estimatedOrganicPosts: number | null;
  staleSources: string[];
};
export type FiredRule = { name: string; feature: string; value: number; threshold: number; points: number };
export type Flag = {
  id: number;
  ticker: string;
  raisedAt: string;
  swing?: Swing | null;
  evidence: {
    score: number;
    modelVersion: string;
    topContributors: Contributor[];
    postCount: number;
    tradeCount: number;
    timing?: FlagTiming | null;
    catalyst: { found: boolean; items: string[]; lookbackStart?: string | null; lookbackEnd?: string | null } | null;
    rules?: FiredRule[];
  };
};
export type Timeline = {
  ticker: string;
  from: string;
  to: string;
  scores: { at: string; score: number; modelVersion: string }[];
  flags: { id: number; at: string; score: number }[];
};

export type FlagDetail = {
  flag: Flag;
  timeline: Timeline;
  staleSources: string[] | null;
  computedAt: string | null;
};

export type MarketMover = { ticker: string; price: number; changePct: number };
export type MarketMovers = {
  asOf: string; feed: string; rangeUniverseSize: number;
  gainers: MarketMover[]; losers: MarketMover[];
  ranges: (MarketMover & { rangePct: number; volume: number; at: string })[];
};
export type Quote = { ticker: string; price: number; changePct: number; prevClose: number; at: string };
export type Quotes = { asOf: string; feed: string; quotes: Quote[] };
export type PriceBar = { at: string; close: number };
export type PriceBars = { ticker: string; from: string; to: string; timeframe: "5Min"; feed: string; bars: PriceBar[] };
export type StockNews = {
  asOf: string; ticker: string | null;
  items: { id: string; title: string; url: string; source: string; publishedAt: string; symbols: string[]; sentiment?: "positive" | "negative" | "neutral" }[];
  sentimentModel?: string; sentimentStatus?: "ready" | "error" | "busy";
};
export type Tone = "positive" | "neutral" | "negative";
export type SentimentPost = { text: string; label: Tone; irony: boolean; createdAt: string; url: string };
export type Sentiment = {
  ticker: string; enabled: boolean; model: string; modelStatus: "disabled" | "loading" | "ready" | "error";
  streamConnected: boolean; asOf: string; windowMinutes: number;
  positive: number; negative: number; neutral: number; total: number; lastPostAt: string | null; dropped: number;
  sample?: { sort: "top" | "latest"; examined: number };
  modelName?: string; ironyModel?: string; irony?: number; posts?: SentimentPost[];
};

// What prices did after past flags, per horizon (minutes) and score band. A track record, not a forecast.
export type OutcomeBand = { horizonMinutes: number; band: string; flags: number; dumped: number; fellTenPercent: number;
  medianReturn: number; medianPeakReturn: number; noTrade: number };
export type OutcomeSummary = { days: number; since: string; bands: OutcomeBand[] };
export const OUTCOME_HORIZONS = [60, 1440, 7200] as const;
// "under 60" appears only when the flag level is set below 60
export const OUTCOME_BANDS = ["under 60", "60-79", "80-99", "100+"] as const;

const count = (n: unknown) => Number.isInteger(n) && (n as number) >= 0;
export function validOutcomeSummary(d: OutcomeSummary): boolean {
  return !!d && Number.isInteger(d.days) && d.days >= 1 && d.days <= 3650 && typeof d.since === "string" && Number.isFinite(Date.parse(d.since))
    && Array.isArray(d.bands) && d.bands.length <= OUTCOME_HORIZONS.length * OUTCOME_BANDS.length
    && d.bands.every((b) => !!b && (OUTCOME_HORIZONS as readonly number[]).includes(b.horizonMinutes)
      && (OUTCOME_BANDS as readonly string[]).includes(b.band) && count(b.flags) && b.flags >= 1
      && count(b.dumped) && b.dumped <= b.flags && count(b.fellTenPercent) && b.fellTenPercent <= b.flags
      && count(b.noTrade) && b.noTrade <= b.flags
      && Number.isFinite(b.medianReturn) && b.medianReturn >= -1 && Number.isFinite(b.medianPeakReturn) && b.medianPeakReturn >= -1);
}

export type CoverageState = "reporting" | "delayed" | "unhealthy" | "awaiting" | "off";
export type SourceCoverage = { source: string; state: CoverageState; lastReportAt: string | null; unhealthySince: string | null };
export type Coverage = { asOf: string; sources: SourceCoverage[] };
const COVERAGE_STATES = new Set(["reporting", "delayed", "unhealthy", "awaiting", "off"]);
const optionalDate = (s: unknown) => s === null || (typeof s === "string" && Number.isFinite(Date.parse(s)));

/** Only the documented fields: a source name, its state and two times. */
export function validCoverage(c: Coverage) {
  return !!c && typeof c.asOf === "string" && Number.isFinite(Date.parse(c.asOf)) && Array.isArray(c.sources) && c.sources.length <= 200
    && c.sources.every((s) => s && Object.keys(s).every((k) => ["source", "state", "lastReportAt", "unhealthySince"].includes(k))
      && typeof s.source === "string" && /^[a-z0-9-]{1,40}$/.test(s.source) && COVERAGE_STATES.has(s.state)
      && optionalDate(s.lastReportAt) && optionalDate(s.unhealthySince));
}

export type DataMode = "mock" | "live";
type Envelope<T> = { notice: string; data: T; mode: DataMode };

// AbortSignal.any and AbortSignal.timeout arrived in Safari 17.4 and 16, Chrome 116 and Firefox 124; Safari 16.4 to
// 17.3 and Firefox 115 ESR would throw on every request without these stand-ins.
export function anySignal(signals: AbortSignal[]): AbortSignal {
  if (typeof AbortSignal.any === "function") return AbortSignal.any(signals);
  const c = new AbortController();
  const stop = (e?: Event) => {
    for (const s of signals) s.removeEventListener("abort", stop);
    c.abort((e?.target as AbortSignal | undefined)?.reason);
  };
  for (const s of signals) {
    if (s.aborted) { c.abort(s.reason); return c.signal; }
    s.addEventListener("abort", stop);
  }
  return c.signal;
}

export function timeoutSignal(ms: number): AbortSignal {
  if (typeof AbortSignal.timeout === "function") return AbortSignal.timeout(ms);
  const c = new AbortController();
  setTimeout(() => c.abort(new DOMException("The operation timed out.", "TimeoutError")), ms);
  return c.signal;
}

/** A failed request. retryAfterMs is the server's Retry-After on a 429 or 503, in milliseconds, when it sent one. */
export class ApiError extends Error {
  readonly status: number;
  readonly retryAfterMs?: number;
  constructor(message: string, status: number, retryAfterMs?: number) {
    super(message);
    this.status = status;
    this.retryAfterMs = retryAfterMs;
  }
}

function retryAfter(res: Response): number | undefined {
  if (res.status !== 429 && res.status !== 503) return undefined;
  const v = res.headers.get("Retry-After");
  if (!v) return undefined;
  const secs = /^\d+$/.test(v.trim()) ? Number(v) : (Date.parse(v) - Date.now()) / 1000;
  return Number.isFinite(secs) && secs > 0 ? Math.min(secs, 600) * 1000 : undefined;
}

// Short timeout so a dead API shows its error state quickly instead of hanging the page.
export async function get<T>(path: string, ms = 6000, signal?: AbortSignal): Promise<Envelope<T>> {
  const deadline = timeoutSignal(ms);
  const res = await fetch(`${API_URL}${path}`, { signal: signal ? anySignal([signal, deadline]) : deadline, cache: "no-store" });
  if (!res.ok) throw new ApiError(`API ${res.status}`, res.status, retryAfter(res));
  const body = await res.json();
  if (!body || typeof body.notice !== "string" || !validPublicData(path, body.data)) throw new Error("Invalid API data");
  const mode = res.headers.get("X-Pumpwatch-Data-Mode") ?? body.mode ?? "live";
  if ((mode !== "mock" && mode !== "live") || (body.mode !== undefined && body.mode !== mode)) throw new Error("Invalid data mode");
  return { ...body, mode };
}

export const STREAM_URL = `${API_URL}/api/v1/flags/stream`;

export type LandingData = { mode: DataMode; ticker: string; score: Score | null; flags: Flag[]; timeline: Timeline };

// Same rule as the backend Validator, so dotted share classes such as BRK.B are accepted.
const validTicker = (t: string) => typeof t === "string" && /^[A-Z.]{1,10}$/.test(t);
const validDate = (s: string) => typeof s === "string" && Number.isFinite(Date.parse(s));
const validScore = (n: number) => Number.isFinite(n) && n >= 0 && n <= 100;
const validCount = (n: number) => Number.isSafeInteger(n) && n >= 0;
const strings = (v: string[]) => Array.isArray(v) && v.every((s) => typeof s === "string");

// Scores, flags and timelines carry counts only. A payload with post text or author keys is rejected, never rendered.
const RAW_KEY = /^(text|raw_?text|body|snippet|handle|did|username|display_?name|author\w*)$/i;
export function hasRawContent(v: unknown): boolean {
  if (Array.isArray(v)) return v.some(hasRawContent);
  if (v && typeof v === "object") return Object.entries(v).some(([k, x]) => RAW_KEY.test(k) || hasRawContent(x));
  return false;
}

// Optional: null or absent means no forecast yet.
export function validSwing(w: Swing | null | undefined): boolean {
  if (w === undefined || w === null) return true;
  const ok = (n: number) => typeof n === "number" && Number.isFinite(n) && n >= 0;
  return typeof w === "object" && ok(w.median) && ok(w.upperBand) && w.upperBand >= w.median
    && /^(calm|elevated|extreme)$/i.test(String(w.regime));
}

function validScoreView(s: Score): boolean {
  return !!(s && validSwing(s.swing) && !hasRawContent(s) && validTicker(s.ticker) && validScore(s.score) && validDate(s.windowEnd)
    && validDate(s.computedAt) && typeof s.modelVersion === "string" && strings(s.staleSources));
}

function validRules(r: FiredRule[] | undefined): boolean {
  return r === undefined || (Array.isArray(r) && r.length <= 20 && r.every((x) => !!x && typeof x === "object"
    && typeof x.name === "string" && x.name.trim() !== "" && typeof x.feature === "string" && x.feature.trim() !== ""
    && [x.value, x.threshold, x.points].every((n) => typeof n === "number" && Number.isFinite(n))));
}

function validTiming(f: Flag): boolean {
  const timing = f.evidence.timing;
  if (timing == null) return true;
  const start = Date.parse(timing.windowStart);
  const end = Date.parse(f.raisedAt);
  const estimate = timing.estimatedOrganicPosts;
  const validPoint = (point: Observation | null, minimum: number) => point === null || !!point
    && validDate(point.at) && Date.parse(point.at) >= minimum && Date.parse(point.at) <= end
    && (point.receivedAt === null || validDate(point.receivedAt));
  return validDate(timing.windowStart) && start < end && strings(timing.staleSources)
    && validPoint(timing.firstTrade, start) && validPoint(timing.firstPost, start)
    && validPoint(timing.latestCatalyst, end - 86400000)
    && (estimate === null || (Number.isFinite(estimate) && estimate >= 0 && estimate <= f.evidence.postCount));
}

function validFlag(f: Flag): boolean {
  return !!(f && validSwing(f.swing) && !hasRawContent(f) && validTicker(f.ticker) && validCount(f.id) && validDate(f.raisedAt)
    && f.evidence && validScore(f.evidence.score) && typeof f.evidence.modelVersion === "string"
    && validCount(f.evidence.postCount) && validCount(f.evidence.tradeCount) && validRules(f.evidence.rules) && validTiming(f)
    && Array.isArray(f.evidence.topContributors) && f.evidence.topContributors.every((c) => c
      && typeof c.featureGroup === "string" && Number.isFinite(c.delta))
    && (f.evidence.catalyst === null || (f.evidence.catalyst && typeof f.evidence.catalyst.found === "boolean"
      && strings(f.evidence.catalyst.items)
      && (f.evidence.catalyst.lookbackStart === undefined || f.evidence.catalyst.lookbackStart === null || validDate(f.evidence.catalyst.lookbackStart))
      && (f.evidence.catalyst.lookbackEnd === undefined || f.evidence.catalyst.lookbackEnd === null || validDate(f.evidence.catalyst.lookbackEnd)))));
}

function validTimeline(t: Timeline): boolean {
  if (!t || hasRawContent(t) || !validTicker(t.ticker) || !validDate(t.from) || !validDate(t.to)
    || !Array.isArray(t.scores) || !Array.isArray(t.flags)) return false;
  const from = Date.parse(t.from);
  const to = Date.parse(t.to);
  if (from >= to || to - from > 48 * 3600e3) return false;
  return t.scores.every((s, i) => s && validDate(s.at) && validScore(s.score) && typeof s.modelVersion === "string"
    && Date.parse(s.at) >= from && Date.parse(s.at) <= to
    && (i === 0 || Date.parse(t.scores[i - 1].at) <= Date.parse(s.at)))
    && t.flags.every((f) => f && validCount(f.id) && validDate(f.at) && validScore(f.score)
      && Date.parse(f.at) >= from && Date.parse(f.at) <= to);
}

function validMovers(data: MarketMovers): boolean {
  const row = (r: MarketMover) => !!r && validTicker(r.ticker) && Number.isFinite(r.price) && r.price > 0 && Number.isFinite(r.changePct);
  return !!data && validDate(data.asOf) && typeof data.feed === "string" && validCount(data.rangeUniverseSize)
    && Array.isArray(data.gainers) && data.gainers.every(row) && Array.isArray(data.losers) && data.losers.every(row)
    && Array.isArray(data.ranges) && data.ranges.every((r) => row(r) && Number.isFinite(r.rangePct) && r.rangePct >= 0 && validCount(r.volume) && validDate(r.at));
}

function validQuotes(data: Quotes): boolean {
  const seen = new Set<string>();
  return !!data && validDate(data.asOf) && typeof data.feed === "string" && Array.isArray(data.quotes) && data.quotes.length <= 30
    && data.quotes.every((q) => !!q && validTicker(q.ticker) && !seen.has(q.ticker) && !!seen.add(q.ticker)
      && Number.isFinite(q.price) && q.price > 0 && Number.isFinite(q.prevClose) && q.prevClose > 0
      && Number.isFinite(q.changePct) && q.changePct > -100 && validDate(q.at));
}

function validPriceBars(data: PriceBars, ticker: string): boolean {
  if (!data || hasRawContent(data) || data.ticker !== ticker || !validDate(data.from) || !validDate(data.to)) return false;
  const from = Date.parse(data.from);
  const to = Date.parse(data.to);
  if (from >= to || to - from > 6 * 3600e3 || data.timeframe !== "5Min" || typeof data.feed !== "string") return false;
  if (!Array.isArray(data.bars) || data.bars.length > 73) return false;
  let prev = -Infinity;
  return data.bars.every((b) => {
    if (!b || !validDate(b.at) || !Number.isFinite(b.close) || b.close <= 0) return false;
    const at = Date.parse(b.at);
    const ok = at >= from && at <= to && at > prev;
    prev = at;
    return ok;
  });
}

function safeLink(value: string) {
  try { const u = new URL(value); return u.protocol === "https:" && !u.username && !u.password; } catch { return false; }
}

function validNews(data: StockNews, ticker: string | null): boolean {
  return !!data && data.ticker === ticker && validDate(data.asOf) && Array.isArray(data.items)
    && data.items.every((i) => i && typeof i.id === "string" && typeof i.title === "string" && i.title.length > 0
      && typeof i.url === "string" && safeLink(i.url) && typeof i.source === "string" && validDate(i.publishedAt)
      && strings(i.symbols) && (i.sentiment === undefined || ["positive", "negative", "neutral"].includes(i.sentiment)))
    && (data.sentimentModel === undefined || typeof data.sentimentModel === "string")
    && (data.sentimentStatus === undefined || ["ready", "error", "busy"].includes(data.sentimentStatus));
}

function validPost(p: SentimentPost): boolean {
  return !!p && typeof p.text === "string" && p.text.length > 0 && p.text.length <= 140 && ["positive", "neutral", "negative"].includes(p.label)
    && typeof p.irony === "boolean" && validDate(p.createdAt) && typeof p.url === "string" && p.url.startsWith("https://bsky.app/profile/") && safeLink(p.url);
}

function validSentiment(data: Sentiment, ticker: string): boolean {
  return !!data && data.ticker === ticker && typeof data.enabled === "boolean" && typeof data.model === "string"
    && ["disabled", "loading", "ready", "error"].includes(data.modelStatus) && typeof data.streamConnected === "boolean"
    && validDate(data.asOf) && Number.isFinite(data.windowMinutes) && data.windowMinutes > 0
    && [data.positive, data.negative, data.neutral, data.total, data.dropped].every(validCount)
    && data.total === data.positive + data.negative + data.neutral && (data.lastPostAt === null || validDate(data.lastPostAt))
      && (data.modelName === undefined || typeof data.modelName === "string") && (data.ironyModel === undefined || typeof data.ironyModel === "string")
      && (data.irony === undefined || (validCount(data.irony) && data.irony <= data.total))
      && (data.posts === undefined || (Array.isArray(data.posts) && data.posts.length <= 15 && data.posts.every(validPost)
        && (["positive", "neutral", "negative"] as const).every((t) => data.posts!.filter((p) => p.label === t).length <= 5)))
    && (data.sample === undefined || (!!data.sample && ["top", "latest"].includes(data.sample.sort)
      && validCount(data.sample.examined) && data.sample.examined <= 50 && data.total <= Math.min(25, data.sample.examined) && data.windowMinutes === 1440));
}

function validFlagDetail(data: FlagDetail, id: number): boolean {
  return !!data && !hasRawContent(data) && validFlag(data.flag) && data.flag.id === id
    && validTimeline(data.timeline) && data.timeline.ticker === data.flag.ticker
    && data.timeline.to === data.flag.raisedAt
    && data.timeline.flags.length === 1 && data.timeline.flags[0].id === id
    && data.timeline.flags[0].at === data.flag.raisedAt
    && (data.staleSources === null || strings(data.staleSources))
    && (data.computedAt === null || validDate(data.computedAt));
}

function validPublicData(path: string, data: unknown): boolean {
  const endpoint = path.split("?")[0];
  if (endpoint === "/api/v1/market-movers") return validMovers(data as MarketMovers);
  if (endpoint === "/api/v1/quotes") return validQuotes(data as Quotes);
  if (endpoint === "/api/v1/news") return validNews(data as StockNews, null);
  const barsTicker = /^\/api\/v1\/tickers\/([A-Z]{1,5}(?:\.[A-Z]{1,2})?)\/bars$/.exec(endpoint)?.[1];
  if (barsTicker) return validPriceBars(data as PriceBars, barsTicker);
  const context = /^\/api\/v1\/tickers\/([A-Z]{1,5}(?:\.[A-Z]{1,2})?)\/(news|sentiment)$/.exec(endpoint);
  if (context) {
    if (context[2] === "news") return validNews(data as StockNews, context[1]);
    const sentiment = data as Sentiment;
    const sample = new URLSearchParams(path.split("?")[1]).get("sample") ?? "stream";
    return validSentiment(sentiment, context[1]) && (sample === "stream" ? sentiment.sample === undefined : sentiment.sample?.sort === sample);
  }
  if (endpoint === "/api/v1/watchlist") return Array.isArray(data) && (data as Score[]).every(validScoreView);
  if (endpoint === "/api/v1/flags") return Array.isArray(data) && (data as Flag[]).every(validFlag);
  const flagId = /^\/api\/v1\/flags\/(\d+)$/.exec(endpoint)?.[1];
  if (flagId) return validFlagDetail(data as FlagDetail, Number(flagId));
  if (endpoint === "/api/v1/outcomes/summary") return validOutcomeSummary(data as OutcomeSummary);
  if (endpoint === "/api/v1/coverage") return validCoverage(data as Coverage);
  const ticker = /^\/api\/v1\/tickers\/([A-Z.]{1,10})\/timeline$/.exec(endpoint)?.[1];
  return !!ticker && validTimeline(data as Timeline) && (data as Timeline).ticker === ticker;
}

export function compareFlags(a: Flag, b: Flag) {
  return Date.parse(b.raisedAt) - Date.parse(a.raisedAt) || b.id - a.id;
}

export function parseFlagEvent(message: string): Flag | null {
  try {
    const flag = JSON.parse(message).data;
    return validFlag(flag) ? flag : null;
  } catch {
    return null;
  }
}

// One deadline covers the snapshot and its history. Invalid or unavailable data keeps the labeled simulation.
export async function loadLandingData(ms = 2500, signal?: AbortSignal): Promise<LandingData | null> {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), ms);
  const combined = signal ? anySignal([controller.signal, signal]) : controller.signal;
  try {
    const [watchlist, recent] = await Promise.all([
      get<Score[]>("/api/v1/watchlist", ms, combined),
      get<Flag[]>("/api/v1/flags?limit=3", ms, combined),
    ]);
    const scores = watchlist.data;
    const flags = recent.data;
    if (watchlist.mode !== recent.mode) return null;
    scores.sort((a, b) => b.score - a.score);
    flags.sort(compareFlags);
    const ticker = flags[0]?.ticker ?? scores[0]?.ticker;
    if (!ticker) return null;
    const history = await get<Timeline>(`/api/v1/tickers/${ticker}/timeline`, ms, combined);
    const timeline = history.data;
    if (history.mode !== watchlist.mode) return null;
    return { mode: watchlist.mode, ticker, score: scores.find((s) => s.ticker === ticker) ?? null, flags, timeline };
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
    controller.abort();
  }
}

/** Every time on the dashboard is New York market time, labelled ET, so the clock, charts and flags agree. */
export const MARKET_TIME_ZONE = "America/New_York";

/** 24-hour New York time of day; `label` adds " ET" (leave it off where a heading already says the zone). */
export function clock(iso: string | Date, label = true) {
  const t = new Date(iso).toLocaleTimeString("en-GB", { timeZone: MARKET_TIME_ZONE, hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false });
  return label ? `${t} ET` : t;
}

/** Hour and minute in New York time, for chart axes. */
export function clockShort(iso: string | Date, label = true) {
  const t = new Date(iso).toLocaleTimeString("en-GB", { timeZone: MARKET_TIME_ZONE, hour: "2-digit", minute: "2-digit", hour12: false });
  return label ? `${t} ET` : t;
}

/** Date and time in New York time, labelled ET. */
export function stamp(iso: string | Date) {
  return `${new Date(iso).toLocaleString("en-US", { timeZone: MARKET_TIME_ZONE, month: "short", day: "numeric", year: "numeric", hour: "numeric", minute: "2-digit", second: "2-digit" })} ET`;
}

export function age(iso: string) {
  const s = Math.max(0, Math.round((Date.now() - Date.parse(iso)) / 1000));
  if (s < 90) return `${s}s ago`;
  if (s < 5400) return `${Math.round(s / 60)}m ago`;
  return `${Math.round(s / 3600)}h ago`;
}


// ---- Stock lookup and the flag assistant. Nothing here is investment advice. ----
export type Lookup = {
  ticker: string; name: string; sector: string; price: number; changePct: number; marketCap: number | null; peRatio: number | null;
  performance: Record<string, number | null>;
  indicators: { sma50: number | null; sma200: number | null; rsi: number | null; low52w: number | null; high52w: number | null; rangePosition: number | null; trend: "above" | "below" | null };
  risk: { beta: number | null; volatilityPct: number | null; movement: string; sensitivity: string; benchmark: string };
  dataMode: DataMode;
};

const isMode = (m: unknown): m is DataMode => m === "mock" || m === "live";
const num = (v: unknown) => typeof v === "number" && Number.isFinite(v);
const nullNum = (v: unknown) => v === null || num(v);

async function send<T>(path: string, init: RequestInit, signal: AbortSignal | undefined, valid: (d: T) => boolean): Promise<{ notice: string; data: T }> {
  const res = await fetch(`${API_URL}${path}`, { ...init, signal: anySignal([...(signal ? [signal] : []), timeoutSignal(20_000)]), cache: "no-store" });
  const body = await res.json().catch(() => null);
  if (!res.ok) throw new Error(typeof body?.error === "string" ? body.error : `Unavailable (${res.status}).`);
  if (typeof body?.notice !== "string" || !body.data || !isMode(body.data.dataMode) || !valid(body.data)) throw new Error("The server sent an unreadable answer.");
  return body;
}

// Every field the panel renders is checked: one string where a number belongs would otherwise throw while rendering.
export function validLookup(d: Lookup, ticker: string): boolean {
  const obj = (v: unknown): v is Record<string, unknown> => !!v && typeof v === "object" && !Array.isArray(v);
  if (!obj(d) || !obj(d.performance) || !obj(d.indicators) || !obj(d.risk)) return false;
  const i = d.indicators, r = d.risk;
  return d.ticker === ticker && num(d.price) && num(d.changePct) && typeof d.name === "string" && typeof d.sector === "string"
    && nullNum(d.marketCap) && nullNum(d.peRatio) && Object.values(d.performance).every(nullNum)
    && [i.sma50, i.sma200, i.rsi, i.low52w, i.high52w, i.rangePosition].every(nullNum)
    && (i.trend === null || i.trend === "above" || i.trend === "below")
    && nullNum(r.beta) && nullNum(r.volatilityPct)
    && typeof r.movement === "string" && typeof r.sensitivity === "string" && typeof r.benchmark === "string";
}

export const getLookup = (ticker: string, signal?: AbortSignal) => send<Lookup>(`/api/v1/lookup/${ticker}`, {}, signal, (d) => validLookup(d, ticker));

export type AssistantSource = { kind: string; title: string; url: string | null };
export type AssistantAnswer = { answer: string; toolsUsed: string[]; sources: AssistantSource[]; llm: "mock" | "gemini"; note: string; dataMode: DataMode };

// The flag assistant. The optional context is the flag on screen (ticker, score, evidence). Errors carry the server's own short message, which never includes provider details.
export async function askAssistant(question: string, signal: AbortSignal, context?: string): Promise<{ notice: string; data: AssistantAnswer }> {
  const res = await fetch(`${API_URL}/api/v1/assistant/ask`, {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(context ? { question, context } : { question }),
    signal: anySignal([signal, timeoutSignal(50_000)]), cache: "no-store",
  });
  const body = await res.json().catch(() => null);
  if (!res.ok) throw new Error(typeof body?.error === "string" ? body.error : `The assistant is unavailable (${res.status}).`);
  const d = body?.data;
  const ok = typeof body?.notice === "string" && d && typeof d.answer === "string" && strings(d.toolsUsed)
    && Array.isArray(d.sources) && d.sources.every((s: AssistantSource) => s && typeof s.kind === "string" && typeof s.title === "string")
    && (d.dataMode === "mock" || d.dataMode === "live") && (d.llm === "mock" || d.llm === "gemini") && typeof d.note === "string";
  if (!ok) throw new Error("The assistant sent an unreadable answer.");
  d.sources = d.sources.map((s: AssistantSource) => ({ ...s, url: s.url && safeLink(s.url) ? s.url : null }));
  return body;
}
