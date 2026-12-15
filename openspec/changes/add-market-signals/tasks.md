# Tasks

- [x] `Signal`, `DailyBar`, `OptionsActivity` records, schema versions, validation and topics
- [x] `SignalRules` and `SignalStage` with `SignalConfig` (`pipeline.signals.*`), unit and topology tests
- [x] `alpaca-signals` connector (daily bars, option contracts, option snapshots) tested with fixture responses
- [x] API: V6 `api_signals`, ingest, `GET /api/v1/signals`
- [x] Recorder keeps the new topics; docker-compose creates them
- [x] Replay benchmark counts day-1 signals per scenario; results in docs/ml/market-signals.md
- [ ] Owner: set `ALPACA_SIGNALS_ENABLED=true` with real keys and check a day of signals
- [ ] Follow-up: show signals in the web app and offer them as webhook alerts
