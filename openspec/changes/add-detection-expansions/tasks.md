# Tasks

- [x] 60 minute view in `LongView` and `RuleScorer`, docs table and parity in `replay_bench`
- [x] `PromoModel` (Java port of the TF-IDF promo scorer) with a parity fixture from Python
- [x] Bluesky `promo-model` setting, `PostRecord.promo`, `Mention.promotional`, `promoShare` feature and rule
- [x] Posts re-keyed by author, `Mention.otherTickers`, `campaignShare` feature and rule
- [x] `OutcomeStage` and `FlagOutcome` on `flag-outcomes`
- [x] `pumpml bars-fetch` and `bars-bench`, tested with a fake Alpaca response and synthetic bars
- [x] `pumpml suspensions`, tested with a fixture feed
- [x] `organicCrowd` in `LongView`, the "organic crowd" row in `RuleScorer`, docs table and parity in `replay_bench`
- [x] Organic crowd by count (no share cut), new-account and copied-post rows from 0.5 and 0.8
- [x] `runUp60` and `giveBack60` in `LongView`; the pump-and-dump shape turns the news rows off in `RuleScorer` and `replay_bench` when `pipeline.dump-shape` is on (off by default)
- [x] Stress scenarios in `MarketScenarios` (pump with a press release, messy meme rally, news move that fades), opt-in with `-Dbench.stress=true`
- [x] Fixes tuned on seed 1 and scored on held-out seeds 2 to 4 in docs/ml/pump-detection-findings.md
- [ ] Owner: run `bars-fetch` with real keys and record the `bars-bench` table
- [ ] Owner: confirm the SEC suspensions feed address opens, then run `pumpml suspensions`
- [ ] Owner: train the promo model with `--tfidf` and set `BLUESKY_PROMO_MODEL` to try the promo feature
