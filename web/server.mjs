import { createServer } from "node:http";
import next from "next";
import { allowUpgrade, applySecurityHeaders, canonicalApiUrl, isApiRequest, refuseUpgrade, sanitizeForwardingHeaders } from "./server-headers.mjs";
import { serveMockApi } from "./mock-api.mjs";
import { loadRootEnv } from "./env.cjs";
import { createMarketMoversLoader } from "./market-movers.mjs";
import { createBarsLoader } from "./price-bars.mjs";
import { createQuotesLoader } from "./market-quotes.mjs";
import { createStockNewsLoader } from "./stock-news.mjs";
import { createNewsSentimentLoader } from "./news-sentiment.mjs";
import { createBlueskySentiment } from "./bluesky-sentiment.mjs";
import { createContextApi } from "./context-api.mjs";
import { createBlueskySearch } from "./bluesky-search.mjs";
import { createLookupApi } from "./lookup-api.mjs";
import { createAssistantApi } from "./assistant-api.mjs";
import { createBudget, createRateLimiter } from "./rate-limit.mjs";
import { SYMBOL } from "./tickers.mjs";

loadRootEnv();
const mode = process.env.DATA_MODE ?? "mock";
if (mode !== "mock" && mode !== "live") throw new Error("DATA_MODE must be mock or live");
const watchlist = (process.env.WATCHLIST ?? "GME,AMC,SNDL").split(",").map((t) => t.trim()).filter((t) => SYMBOL.test(t));
const credentials = { keyId: process.env.ALPACA_KEY_ID, secretKey: process.env.ALPACA_SECRET_KEY };
// Bars and quotes share one Alpaca allowance; news keeps its own 90 a minute, under Alpaca's 200 for the key.
const alpacaBudget = createBudget({ perMinute: 90 });
// Each client may cause at most 20 of those calls a minute (cache misses only), so one client cannot use them all up.
const alpacaPerClient = createRateLimiter({ perClient: 20, all: Number.MAX_SAFE_INTEGER });
const sentiment = createBlueskySentiment({ watchlist, enabled: mode === "live" && process.env.SENTIMENT_ENABLED === "true" });
const loadQuotes = createQuotesLoader({ ...credentials, feed: process.env.ALPACA_FEED ?? "iex", budget: alpacaBudget,
  clientBudget: alpacaPerClient });
const contextApi = createContextApi({
  loadBars: createBarsLoader({ ...credentials, feed: process.env.ALPACA_FEED ?? "iex", budget: alpacaBudget,
    clientBudget: alpacaPerClient }),
  loadMovers: createMarketMoversLoader({ ...credentials, feed: process.env.ALPACA_FEED ?? "iex", watchlist }),
  loadNews: createNewsSentimentLoader({ loadNews: createStockNewsLoader({ ...credentials, clientBudget: alpacaPerClient }), enabled: process.env.NEWS_SENTIMENT_ENABLED === "true" }), sentiment,
  loadQuotes,
  // Each client may start at most 5 searches a minute (cache misses only), out of 30 for the whole host.
  loadRecentSentiment: createBlueskySearch({ sentiment, clientBudget: createRateLimiter({ perClient: 5, all: Number.MAX_SAFE_INTEGER }) }),
});

// RESEARCH_ORIGIN is the private lookup and assistant service; unset means those routes answer 503.
const lookup = createLookupApi({ origin: process.env.RESEARCH_ORIGIN?.replace(/\/$/, "") });

// The research assistant (Gemini, or the rule-based mock when there is no key) lives in the same private service.
// This door validates and rate-limits first (2 KB JSON, 300 characters, 5 per minute per client, 30 overall).
const assistant = createAssistantApi({ origin: process.env.RESEARCH_ORIGIN?.replace(/\/$/, "") });

const dev = process.argv.includes("--dev");
const port = Number(process.env.PORT ?? 3000);
const hostname = process.env.HOSTNAME ?? "0.0.0.0";
const app = next({ dev, webpack: true, hostname, port });
await app.prepare();
const handle = app.getRequestHandler();
const server = createServer((request, response) => {
  // Next's stock proxy preserves caller-provided forwarding headers. Set them from the actual socket instead.
  sanitizeForwardingHeaders(request);
  applySecurityHeaders(response);
  if (isApiRequest(request.url)) {
    request.url = canonicalApiUrl(request.url);
    if (assistant(request, response)) return;
    if (lookup(request, response)) return; // before the mock branch: the service labels its own data mode
    if (mode === "mock") {
      try {
        return serveMockApi(request, response);
      } catch {
        // A throw here is outside any promise, so without this one bad request would stop the whole server.
        if (!response.headersSent) response.writeHead(500, { "Content-Type": "application/json" });
        response.end();
        return;
      }
    }
    response.setHeader("X-Pumpwatch-Data-Mode", "live");
    if (contextApi(request, response)) return;
  }
  handle(request, response).catch(() => {
    if (!response.headersSent) response.writeHead(500);
    response.end();
  });
});
server.on("upgrade", (request, socket, head) => {
  if (!allowUpgrade(request.url, dev)) return refuseUpgrade(socket);
  sanitizeForwardingHeaders(request);
  app.getUpgradeHandler()(request, socket, head);
});
server.on("error", (error) => {
  console.error(`Unable to start Pumpwatch: ${error.message}`);
  app.close().finally(() => process.exit(1));
});
server.listen(port, hostname, () => {
  console.log(`Pumpwatch ready on port ${port} (${mode} data)`);
  void sentiment.start();
});
for (const signal of ["SIGINT", "SIGTERM"]) {
  process.on(signal, () => {
    sentiment.stop();
    server.close(() => app.close().then(() => process.exit(0)));
    server.closeAllConnections(); // SSE must not keep the port open during shutdown.
  });
}
