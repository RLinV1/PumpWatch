// Live-stream test with real SSE clients. A client counts as live only if bytes reach it: an open socket proves nothing,
// because a buffering hop holds connections open while delivering no events.
// Usage: BASE=http://127.0.0.1 CONNS=1000 node load/stream.mjs
// INSERT_FLAG=1 (local stack only) also inserts one flag through docker compose and times its arrival at every client.
// EXPECT_MODE=mock|live fails fast when the target serves the other data mode, so mock and Java runs never mix.
// GATE=1 exits 1 unless every client stayed connected for the hold and, with INSERT_FLAG, every client got the flag.
import { spawn } from "node:child_process";
import { mkdirSync, writeFileSync } from "node:fs";
import http from "node:http";
import { FrameParser } from "./sse-frames.mjs";

const BASE = process.env.BASE ?? "http://127.0.0.1";
const CONNS = Number(process.env.CONNS ?? 1000);
const RAMP_MS = Number(process.env.RAMP ?? 10) * 1000; // a same-instant burst overflows the host accept queue
const HOLD_MS = Number(process.env.HOLD ?? 20) * 1000; // longer than the API's 15 s heartbeat
const agent = new http.Agent({ keepAlive: false, maxSockets: Infinity });
const marker = `stream-${Date.now()}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let open = 0, refused = 0, dropped = 0, droppedBeforeEnd = 0, receiving = 0, sentAt = 0, holding = true;
const latencies = [], firstBytes = [];

// Preflight: the target must answer the read API, in the expected data mode when one is given.
const mode = await new Promise((resolve) => {
  http.get(`${BASE}/api/v1/watchlist`, { agent }, (res) => { res.resume(); resolve(res.statusCode === 200 ? res.headers["x-pumpwatch-data-mode"] ?? "live" : null); })
    .on("error", () => resolve(null));
});
if (!mode || (process.env.EXPECT_MODE && mode !== process.env.EXPECT_MODE)) {
  console.error(`preflight failed: ${BASE} answered ${mode ?? "nothing"}, expected ${process.env.EXPECT_MODE ?? "a 200"}`);
  process.exit(2);
}

function connect() {
  const startedAt = Date.now();
  const req = http.get(`${BASE}/api/v1/flags/stream`, { agent, headers: { Accept: "text/event-stream", "Accept-Encoding": "gzip" } }, (res) => {
    if (res.statusCode !== 200) { refused++; res.resume(); return; }
    open++;
    let bytes = false, seen = false;
    const frames = new FrameParser();
    res.setEncoding("utf8");
    res.on("data", (chunk) => {
      if (!bytes) { bytes = true; receiving++; firstBytes.push(Date.now() - startedAt); }
      for (const f of frames.push(chunk)) {
        if (!seen && sentAt && f.data.includes(marker)) { seen = true; latencies.push(Date.now() - sentAt); }
      }
    });
    res.on("close", () => { open--; dropped++; if (holding) droppedBeforeEnd++; });
  });
  req.on("error", () => { refused++; });
}

for (let i = 0; i < CONNS; i++) setTimeout(connect, (RAMP_MS * i) / CONNS);
await sleep(RAMP_MS + 2000);

if (process.env.INSERT_FLAG) {
  // psql starts first, so the clock covers commit, API poll and delivery, not docker start-up
  const psql = spawn("docker", ["compose", "exec", "-T", "postgres", "psql", "-q", "-U", "pumpwatch", "-d", "pumpwatch"], { stdio: ["pipe", "ignore", "inherit"] });
  await sleep(3000);
  sentAt = Date.now();
  psql.stdin.write(`INSERT INTO api_flags (run_id, topic, kafka_partition, kafka_offset, ticker, raised_at, evidence)
    VALUES ('live', 'load-seed', 1, ${sentAt}, 'GME', now(), '{"score":74,"modelVersion":"${marker}","topContributors":[],"postCount":1,"tradeCount":1,"catalyst":null}'::jsonb);\n`);
  psql.stdin.end();
  var insertFailed = await new Promise((resolve) => { psql.on("close", (code) => resolve(code !== 0)); psql.on("error", () => resolve(true)); });
}
await sleep(HOLD_MS);
holding = false;

latencies.sort((a, b) => a - b);
firstBytes.sort((a, b) => a - b);
const pct = (xs, p) => xs[Math.min(xs.length - 1, Math.floor(xs.length * p))] ?? null;
const inserted = !!process.env.INSERT_FLAG;
const out = { target: BASE, mode, conns: CONNS, hold_s: HOLD_MS / 1000, date: new Date().toISOString(), open, receiving, dropped,
  dropped_before_end: droppedBeforeEnd, refused, first_bytes_p50_ms: pct(firstBytes, 0.5), first_bytes_p95_ms: pct(firstBytes, 0.95),
  flag_inserted: inserted ? !insertFailed : null, flag_delivered: latencies.length, flag_missing: inserted ? CONNS - refused - latencies.length : null,
  flag_p50_ms: pct(latencies, 0.5), flag_p95_ms: pct(latencies, 0.95), flag_max_ms: latencies.at(-1) ?? null };
const problems = [];
if (refused) problems.push(`${refused} refused`);
if (droppedBeforeEnd) problems.push(`${droppedBeforeEnd} dropped before the hold ended`);
if (receiving < CONNS - refused) problems.push(`${CONNS - refused - receiving} never received a byte`);
if (inserted && insertFailed) problems.push("the synthetic flag insert failed");
if (inserted && !insertFailed && out.flag_missing) problems.push(`${out.flag_missing} clients missed the flag`);
out.gate = problems.length ? `fail: ${problems.join("; ")}` : "pass";
mkdirSync("load/results", { recursive: true });
writeFileSync("load/results/stream.json", JSON.stringify(out, null, 2));
console.log(JSON.stringify(out));
process.exit(process.env.GATE && problems.length ? 1 : 0);
