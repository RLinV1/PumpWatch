#!/usr/bin/env bash
# Usage: BASE=http://<ip> VUS=100 CONNS=1000 RATE_LIMIT=100000 [EXPECT_MODE=live EXPECT_SEED=1 FROM=... TO=... GATE=1] load/run.sh
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p load/results
if command -v k6 >/dev/null; then K6=(k6); else K6=(docker run --rm -i --user "$(id -u):$(id -g)" -v "$PWD:/w" -w /w -e BASE -e VUS -e RATE_LIMIT -e EXPECT_MODE -e EXPECT_SEED -e FROM -e TO grafana/k6); fi
if command -v node >/dev/null; then NODE=(node); else NODE=(docker run --rm -i --user "$(id -u):$(id -g)" -v "$PWD:/w" -w /w -e BASE -e CONNS -e HOLD -e RAMP -e EXPECT_MODE -e GATE -e INSERT_FLAG node:20-alpine node); fi
"${K6[@]}" run load/api.js
"${NODE[@]}" load/stream.mjs
"${NODE[@]}" -e '
const a=require("./load/results/api.json"),s=require("./load/results/stream.json");
require("fs").writeFileSync("load/results/summary.md",
`# Load test summary\n\n- Target: ${a.target}\n- Date: ${a.date}\n- Virtual users: ${a.vus}\n- API rate limit per client: ${a.rate_limit}\n- Requests: ${a.requests} (${a.rps} req/s), successful ${a.successful} (${a.successful_rps} req/s)\n- Latency (successful responses): ${a.p50_ms === null ? "unavailable, no successful response" : `p50 ${a.p50_ms} ms, p95 ${a.p95_ms} ms, p99 ${a.p99_ms === null ? "unavailable" : `${a.p99_ms} ms`}`}\n- Error rate: ${(a.error_rate*100).toFixed(2)}%\n- Rate limited (429): ${a.rate_limited}\n- Live stream (${s.mode}): ${s.receiving}/${s.conns} clients receiving data after ${s.hold_s}s, ${s.dropped_before_end} dropped before the end, ${s.refused} refused; first bytes p50 ${s.first_bytes_p50_ms} ms\n- Stream gate: ${s.gate}\n${s.flag_delivered?`- Flag delivery: ${s.flag_delivered} clients, p50 ${s.flag_p50_ms} ms, p95 ${s.flag_p95_ms} ms\n`:""}`)'
cat load/results/summary.md
