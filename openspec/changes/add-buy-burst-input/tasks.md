# Tasks

- [x] `bursts` in `Agg` and `FeatureStage`, `burstRatio` in `LongView`, opt-in rows in `RuleScorer`, with tests
- [x] `pipeline.buy-bursts` setting (default false) and the rows in docs/ml/rule-scorer.md, checked by `RuleScorerTest`
- [x] Synthetic replay check: zero bursts by construction, identical results with the setting on and off
- [x] `pumpml trades-fetch` and `trades-bench`, tested with fake Alpaca responses
- [ ] Owner: run `trades-fetch` and `trades-bench` and decide by the rule in docs/ml/buy-bursts.md
