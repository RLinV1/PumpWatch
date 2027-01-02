const NOTICE = "Risk signal only. Not investment advice. Pumpwatch is a non-commercial project.";

// These reads stay on the web host so provider credentials never reach the browser.
import { parseSymbols } from "./market-quotes.mjs";
import { parseBarsWindow } from "./price-bars.mjs";
import { SYMBOL } from "./tickers.mjs";
import { clientKey, createRateLimiter } from "./rate-limit.mjs";

// The dashboard polls about once a minute per panel; 120 a minute per client leaves room for several tabs.
export const CONTEXT_LIMIT = { client: 120, all: 1200 };

export function createContextApi({ loadMovers, loadNews, loadQuotes, loadBars, sentiment, loadRecentSentiment,
  allowed = createRateLimiter({ perClient: CONTEXT_LIMIT.client, all: CONTEXT_LIMIT.all }) }) {
  return (request, response) => {
    const url = new URL(request.url, "http://localhost");
    const match = /^\/api\/v1\/tickers\/([^/]+)\/(news|sentiment|bars)$/.exec(url.pathname);
    if (!match && !["/api/v1/news", "/api/v1/market-movers", "/api/v1/quotes"].includes(url.pathname)) return false;
    const json = (status, data, error) => {
      if (response.destroyed || response.writableEnded) return;
      response.setHeader("Cache-Control", "no-store");
      response.setHeader("X-Pumpwatch-Data-Mode", "live");
      response.writeHead(status, { "Content-Type": "application/json" });
      response.end(JSON.stringify({ notice: NOTICE, mode: "live", ...(error ? { error } : { data }) }));
    };
    if (request.method !== "GET") { response.setHeader("Allow", "GET"); json(405, null, "Read-only API"); return true; }
    // The server already replaced x-forwarded-for with the real peer (see server-headers.mjs).
    if (!allowed(request.headers?.["x-forwarded-for"] ?? "unknown")) {
      response.setHeader("Retry-After", "60");
      json(429, null, "Too many requests. Try again in a minute.");
      return true;
    }
    if (url.searchParams.has("runId") || (match && !SYMBOL.test(match[1]))) { json(400, null, "Invalid context request"); return true; }
    const symbols = url.pathname === "/api/v1/quotes" ? parseSymbols(url.searchParams.get("symbols")) : null;
    if (url.pathname === "/api/v1/quotes" && !symbols) { json(400, null, "Invalid symbols"); return true; }
    const sample = url.searchParams.get("sample") ?? "stream";
    if (match?.[2] === "sentiment" && !["stream", "top", "latest"].includes(sample)) { json(400, null, "Invalid sentiment sample"); return true; }
    const win = match?.[2] === "bars" ? parseBarsWindow(url.searchParams, Date.now()) : null;
    if (match?.[2] === "bars" && !win) { json(400, null, "Invalid time range (maximum 6 hours)"); return true; }
    const client = clientKey(request.headers?.["x-forwarded-for"] ?? "unknown"); // the Alpaca loaders' per-client allowance
    Promise.resolve().then(() => match ? match[2] === "news" ? loadNews(match[1], client) : match[2] === "bars" ? loadBars(match[1], win.from, win.to, client) : sample === "stream" ? sentiment.snapshot(match[1], client) : loadRecentSentiment(match[1], sample, client)
      : url.pathname === "/api/v1/news" ? loadNews(null, client) : symbols ? loadQuotes(symbols, client) : loadMovers())
      .then((data) => json(200, data), () => { response.setHeader("Retry-After", "5"); json(503, null, "Data is temporarily unavailable"); });
    return true;
  };
}
