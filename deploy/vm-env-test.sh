#!/usr/bin/env bash
# Usage: bash deploy/vm-env-test.sh   (checks that nothing sensitive reaches the public VM's .env and that Caddy routes the flag stream by DATA_MODE; needs Docker)
set -euo pipefail
cd "$(dirname "$0")/.."
out=$(printf '%s\n' BLUESKY_ENABLED=true SEC_ENABLED=true SEC_USER_AGENT=x@y GEMINI_API_KEY=k ALPACA_KEY_ID=a \
  REDDIT_CLIENT_SECRET=s FINNHUB_TOKEN=t ALERTS_WEBHOOK_URLS=https://x 'export ALPACA_ENABLED=true' DATA_MODE=live \
  'export POSTGRES_PASSWORD=pw' WATCHLIST=GME API_MAX_STREAMS=2000 API_MAX_STREAMS_PER_CLIENT=1500 | bash deploy/vm-env.sh)
fail() { echo "FAIL: $1" >&2; exit 1; }
! grep -q '^export' <<<"$out" || fail "export prefix kept"
for leak in x@y GEMINI k= https://x ALPACA_KEY REDDIT_CLIENT FINNHUB_TOKEN DATA_MODE=live =true; do
  ! grep -qF -- "$leak" <<<"$out" || fail "leaked $leak"
done
for want in POSTGRES_PASSWORD=pw WATCHLIST=GME BLUESKY_ENABLED=false SEC_ENABLED=false ALERTS_ENABLED=false \
  ALPACA_ENABLED=false SENTIMENT_ENABLED=false DATA_MODE=mock RESEARCH_USE_MOCK_DATA=1 USE_MOCK_LLM=1 \
  API_MAX_STREAMS=2000 API_MAX_STREAMS_PER_CLIENT=1500; do
  grep -qxF -- "$want" <<<"$out" || fail "missing $want"
done
[ "$(DEPLOY_DATA_MODE=live bash deploy/vm-env.sh </dev/null | grep -c '^DATA_MODE=live$')" = 1 ] || fail "DEPLOY_DATA_MODE=live"
for weak in '' 'POSTGRES_PASSWORD=' 'POSTGRES_PASSWORD=pumpwatch' 'POSTGRES_PASSWORD="pumpwatch"' 'POSTGRES_PASSWORD=short' \
  $'POSTGRES_PASSWORD=a-long-enough-one\nPOSTGRES_PASSWORD=pumpwatch' 'POSTGRES_PASSWORD=pumpwatch   # change me' \
  $'POSTGRES_PASSWORD=elevenchars\r' 'POSTGRES_PASSWORD="pumpwatch" # default' 'POSTGRES_PASSWORD=ab$cdefghijklmnop' \
  'POSTGRES_PASSWORD="ab${X}cdefghijklmnop"'; do
  ! printf '%s\n' "$weak" | bash deploy/db-password-check.sh 2>/dev/null || fail "weak password accepted: $weak"
done
for strong in 'POSTGRES_PASSWORD=correct-horse-battery' "export POSTGRES_PASSWORD='correct-horse-battery'" \
  'POSTGRES_PASSWORD=correct-horse-battery # set Jan 1' 'POSTGRES_PASSWORD="has # inside it"' \
  $'POSTGRES_PASSWORD=correct-horse-battery\r' "POSTGRES_PASSWORD='dollar\$sign-is-fine-here'"; do
  printf '%s\n' "$strong" | bash deploy/db-password-check.sh || fail "strong password refused: $strong"
done
export MSYS_NO_PATHCONV=1
for mode in mock live; do
  [ "$(DATA_MODE=$mode docker compose --profile apps config --format json | node -e \
    'process.stdout.write(JSON.parse(require("fs").readFileSync(0, "utf8")).services.proxy.environment?.DATA_MODE ?? "")')" = "$mode" ] \
    || fail "proxy does not get DATA_MODE=$mode"
done
for want in mock=web:3000 live=api:8083; do
  mode=${want%%=*}
  route=$(docker run --rm -i -e DATA_MODE="$mode" caddy:2.11.9-alpine@sha256:003a97808e781aa9f7e75cc2f43d34d461099031faf5e20faefb9f61126836f0 caddy adapt --adapter caddyfile --config /dev/stdin \
    <deploy/Caddyfile | node -e '
      const find = (o) => o && typeof o === "object" && (JSON.stringify(o.match ?? []).includes("\"/api/v1/flags/stream\"")
        ? o : Object.values(o).map(find).find(Boolean));
      process.stdout.write(JSON.stringify(find(JSON.parse(require("fs").readFileSync(0, "utf8"))) ?? ""));')
  [ "$(grep -o '"dial":"[^"]*"' <<<"$route")" = "\"dial\":\"${want#*=}\"" ] || fail "$mode stream does not go only to ${want#*=}"
  grep -qF '"flush_interval":-1' <<<"$route" || fail "$mode stream is buffered"
  ! grep -qF '"encode"' <<<"$route" || fail "$mode stream is compressed"
done
echo "vm-env ok"
