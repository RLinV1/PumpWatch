# Tasks

- [x] `AggSerde` binary format with JSON fallback, used for panes and windows, with tests
- [x] Opt-in timing of the state work per tick (`FeatureStagePerfTest`), JSON against binary
- [x] Replay with both formats on one seed: byte-identical output
- [x] `pipeline.stale-news` setting (default false) in `RuleScorer`, the replay benchmark and `pumpml replay-bench`
- [x] `bench.newsRamp` replay knob (default 2,20, unchanged tapes)
- [x] Tune on seed 1, score once on seeds 5 and 6 and a harder seed 7
- [ ] Owner: decide whether to turn `pipeline.stale-news` on after watching real news moves (docs/ml/pump-detection-findings.md)
