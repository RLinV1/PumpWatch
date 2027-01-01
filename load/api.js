// Read-API load test. BASE defaults to the local proxy; set VUS to change the peak.
import http from "k6/http";
import { check } from "k6";
import { Counter, Rate } from "k6/metrics";

const BASE = __ENV.BASE || "http://localhost";
const VUS = Number(__ENV.VUS || 100);
const RATE_LIMIT = __ENV.RATE_LIMIT || "unknown (set RATE_LIMIT to the API_RATE_LIMIT_PER_MINUTE in use)";
const limited = new Counter("rate_limited"); // 429s are the limiter working, not failures
const succeeded = new Counter("succeeded");
const failed = new Counter("failed_non_429");
// An explicit timeline range, so an empty 200 after the six-hour default window passes no preflight by accident.
const FROM = __ENV.FROM, TO = __ENV.TO;

export const options = {
  summaryTrendStats: ["avg", "min", "med", "max", "p(90)", "p(95)", "p(99)"],
  scenarios: {
    ramp: {
      executor: "ramping-vus",
      stages: [
        { duration: "20s", target: VUS },
        { duration: "60s", target: VUS },
        { duration: "10s", target: 0 },
      ],
    },
  },
  thresholds: {
    "http_req_duration{expected_response:true}": ["p(95)<500"],
    errors: ["rate<0.01"],
  },
};
const errors = new Rate("errors");

const TIMELINE = `/api/v1/tickers/GME/timeline${FROM && TO ? `?from=${FROM}&to=${TO}` : ""}`;
const PATHS = ["/api/v1/watchlist", "/api/v1/flags?limit=20", TIMELINE];

// Preflight: confirm the target before measuring. EXPECT_MODE=mock|live fails on the other mode; EXPECT_SEED=1 (the
// load/seed.sql fixture) also needs seeded watchlist rows and, with FROM and TO, timeline scores.
export function setup() {
  const w = http.get(BASE + "/api/v1/watchlist");
  if (w.status !== 200) throw new Error(`preflight: watchlist answered ${w.status}`);
  const mode = w.headers["X-Pumpwatch-Data-Mode"] || "live";
  if (__ENV.EXPECT_MODE && mode !== __ENV.EXPECT_MODE) throw new Error(`preflight: target serves ${mode}, expected ${__ENV.EXPECT_MODE}`);
  if (__ENV.EXPECT_SEED) {
    if (!(w.json("data") || []).length) throw new Error("preflight: no seeded watchlist rows");
    const t = http.get(BASE + TIMELINE);
    if (t.status !== 200 || !(t.json("data.scores") || []).length) throw new Error("preflight: no seeded timeline scores (set FROM and TO)");
  }
  return { mode };
}

export default function () {
  const res = http.get(BASE + PATHS[Math.floor(Math.random() * PATHS.length)]);
  if (res.status === 429) {
    limited.add(1);
    return;
  }
  const ok = check(res, { "status 200": (r) => r.status === 200 });
  errors.add(!ok);
  (ok ? succeeded : failed).add(1);
}

export function handleSummary(data) {
  const m = data.metrics;
  // latency of successful responses only: 429s return fast and would flatter the percentiles
  // With no successful response there is no success latency: say so instead of reporting the 429s' timings.
  const ok = m.succeeded?.values.count
    ?? m.http_reqs.values.count - (m.rate_limited?.values.count ?? 0) - (m.failed_non_429?.values.count ?? 0);
  const d = ok > 0 ? (m["http_req_duration{expected_response:true}"] ?? m.http_req_duration).values : undefined;
  const ms = (v) => (d && Number.isFinite(v) ? +v.toFixed(1) : null);
  const seconds = (data.state?.testRunDurationMs ?? 0) / 1000;
  const out = {
    target: BASE, vus: VUS, rate_limit: RATE_LIMIT, date: new Date().toISOString(),
    requests: m.http_reqs.values.count, rps: +m.http_reqs.values.rate.toFixed(1),
    successful: ok, successful_rps: seconds > 0 ? +(ok / seconds).toFixed(1) : 0,
    p50_ms: ms(d?.med), p95_ms: ms(d?.["p(95)"]), p99_ms: ms(d?.["p(99)"]),
    error_rate: +(m.errors?.values.rate ?? 0).toFixed(4),
    errors_non_429: m.failed_non_429?.values.count ?? 0,
    rate_limited: m.rate_limited?.values.count ?? 0,
  };
  return { "load/results/api.json": JSON.stringify(out, null, 2), stdout: JSON.stringify(out) + "\n" };
}
