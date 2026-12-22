# Checking stale news on real news moves

`pipeline.stale-news` (off by default) stops the news and filing deductions in a table once that table's span began
20 minutes or more after the latest story. On the synthetic replay it caught most press-release pumps before the top
(11 of 40 to 32 of 40 on fresh seeds), but on a seed where news moves kept climbing for an hour it flagged 12 of 20 of
them ([pump-detection-findings.md](pump-detection-findings.md)). Whether to turn it on depends on how real stocks move
after real news, which the cloud machine cannot see. `pumpml news-bench` measures that cost on your watchlist.

## Run it (your machine, your keys)

```
cd ml
set -a; . ../.env; set +a
python -m pumpml news-fetch --days 30
python -m pumpml news-bench --out data/news/report.json
```

`news-fetch` reads Alpaca news for `WATCHLIST` (or `--symbols A,B,C`) over the last 30 days, then one-minute bars for
every day that had a story during market hours, from the previous evening so the first story of the morning has its
hour of volume baseline. Keys come from the environment and are never printed or written. Only each story's id,
symbol, time and source are kept, never its headline or text. Everything goes to `ml/data/news/`, which is gitignored.

## What it measures

Every 5 minute window in the three hours after each market-hours story is scored with the market rows of rules-v1
(5, 30 and 60 minute views) and the news rows the pipeline computes from news alone (`newsOutlets6h`,
`catalystPrecededMove`, `minutesSinceCatalyst`, the same rules as `Ctx.catalystFeatures`), once as shipped and once with
stale news. These are real news moves, so a story that flags only with stale news on is a false flag that the setting
adds. The report also counts stories still up 5% or more between 20 and 60 minutes after they landed, the shape the
setting cannot tell from a pump.

It does not measure what stale news gains: bars carry no posts, so a pump's mention surge is missing here.
SEC filings are not read either, so the filing row never counts; a story day with an 8-K would score a little lower
with stale news off than it does live.

## Decision rule

Set before any real data was seen, so it stays a test: turn `pipeline.stale-news` on only if it adds flags on at most
5% of real market-hours stories. Above that, one false flag in twenty news moves outweighs the press-release pumps it
gains on a watchlist that sees far more news than pumps. Do not change the 20 minute gap to fit this run; that would
tune the rule on its own test.
