# Proposal

## Why

Pump flags answer one question: does this move look manipulated? The owner also wants to know when something unusual is happening that is not a pump: a meme rally driven by ordinary accounts, heavy trading against a stock's own normal, very large trades, fast run-ups over a day, a week or a month, and unusual options activity. Folding these into the pump score would blur it, so they get their own alerts.

## What Changes

- New `signals` topic and `Signal` record (kinds `hype`, `unusual-volume`, `block-trade`, `run-up-day`, `run-up-week`, `run-up-month`, `unusual-options`), each with a one-line summary and the numbers behind it.
- New `SignalStage` in the pipeline (`pipeline.signals.*`, on by default) reading features, trades, daily bars and options summaries. It never changes a score or a flag.
- New opt-in connector `alpaca-signals` (`ALPACA_SIGNALS_ENABLED`, off by default): daily bars once a day, and during market hours option chain snapshots plus open interest every 15 minutes, published to new `daily-bars` and `options-activity` topics. It uses Alpaca's free `indicative` options feed (15 minutes delayed) unless the owner sets `opra`, which needs a paid subscription.
- API: `api_signals` table (V6), ingest of live and replay `signals` topics, `GET /api/v1/signals?ticker=&kind=&limit=&runId=`.
- The recorder keeps `daily-bars`, `options-activity` and `signals`, so replays reproduce them.
- The replay benchmark counts day-1 signals per scenario.
- Out of scope: web UI and webhook alerts for signals, a holiday calendar, dark-pool or OTC prints (not in the free feeds).

## Capabilities

### New Capabilities
- `market-signals`: the signal kinds, their rules, the inputs above and the read endpoint.

## Impact

- Pipeline: one new state store (`signal-state`, at most 40 days, 12 windows and 7 timestamps per ticker) and one output topic.
- Connectors: one new source sharing Alpaca's 200 requests a minute with `alpaca` and `alpaca-news` (40 a minute by default).
- docker-compose creates `daily-bars`, `options-activity` and `signals`.
- No paid APIs by default. Alpaca keys stay on the owner's machine.
