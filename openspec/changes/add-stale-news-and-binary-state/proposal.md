# Proposal

## Why

Two weak spots with room left, both measurable without the owner's data. Pumps that ship with their own press release
were caught 4 of 20 times on the tuning replay: the news rows take 35 points off for the whole day, so a pump that
starts climbing 20 minutes after its own wire story never reaches the flag level. And the feature stage stores every
15 second pane and every window as JSON, which it reads and writes back once per trade; on a busy ticker that was most
of the stage's CPU, and the buy-burst counts made each pane bigger.

## What Changes

- `RuleScorer` gains an opt-in setting, `pipeline.stale-news` (default false): in a table whose span (5, 30 or 60
  minutes) began 20 minutes or more after the latest catalyst, the news, filing and catalyst-timing rows stop counting
  and the flag lists "move started after the news" (0 points). The organic crowd row still counts.
- The 20 minutes was chosen on the tuning seed (seed 1) and scored once on fresh seeds, including a harder one where
  news moves take up to 60 minutes to peak (new replay knob `bench.newsRamp`).
- `FeatureStage` stores panes and windows with `AggSerde`, a versioned binary format. It still reads JSON values written
  by earlier versions, so state restored from an existing changelog keeps working.

## Impact

- Default scoring is unchanged: the setting is off. Replays with old and new state formats give byte-identical output.
- Changelog topics for panes and windows carry binary values after the upgrade. Rolling back to an earlier version
  would not read them; reset the application's state stores (or keep the old changelog) before rolling back.
