# Tasks

- [x] Scenario generator for pumps (fast, slow, social) and normal moves (news with and without feeds, meme rally, earnings gap, volatile large cap, thin prints, quiet)
- [x] Opt-in replay test that runs scenarios through the topology and writes a CSV
- [x] `pumpml replay-bench` with rule, anomaly, 30 minute and learned scorers
- [x] Fix the zero mention and volume baselines in `FeatureStage`, with tests
- [x] Results and limits in `docs/ml/detection-benchmark.md`
- [x] 30 minute view in rules-v1 (`LongView`, `RuleScorer`), docs table and Java/Python parity
- [x] SEC filings feed on by default, waiting for `SEC_USER_AGENT` instead of failing startup
- [ ] Replay labelled episodes with recorded real minute bars
