# Rule scorer (`rules-v1`) and anomaly baseline (`anomaly-v1`)

The transparent scorers that run before any trained model exists. Both read the features of one window length
(`pipeline.scoring-window-minutes`, default 5) and add points. `pipeline.scorer` picks one: `rules` (default) or
`anomaly`. `RuleScorerTest` fails if the tables below and `RuleScorer.TERMS` / `RuleScorer.ANOMALY_TERMS` differ, so
edit both together.

How a term scores: for each term, find the highest row whose feature value is **at least** the threshold; that row's
points are the term's points. A term with no matching row adds nothing. The score is the sum of all terms, kept
between 0 and 100. A flag needs the score to reach `pipeline.flag-level` (default 60).

Catalyst terms have negative points: a filing or news item that came before the move is an ordinary reason for a
move, so it lowers the score. They can never raise it, and the score never goes below 0.

## Rule table (`rules-v1`)

| Term | Group | Feature | At least | Points |
| --- | --- | --- | --- | --- |
| mention surge | social | `mentionRatio` | 3 | 20 |
| mention surge | social | `mentionRatio` | 10 | 35 |
| broad chatter | social | `distinctAuthors` | 5 | 5 |
| broad chatter | social | `distinctAuthors` | 20 | 10 |
| new accounts | social | `newAccountShare` | 0.5 | 5 |
| new accounts | social | `newAccountShare` | 0.8 | 10 |
| copied posts | social | `duplicateShare` | 0.5 | 5 |
| copied posts | social | `duplicateShare` | 0.8 | 10 |
| promotional language | social | `promoShare` | 0.5 | 10 |
| multi-ticker pushers | social | `campaignShare` | 0.3 | 5 |
| multi-ticker pushers | social | `campaignShare` | 0.6 | 10 |
| price jump | market | `return` | 0.05 | 20 |
| price jump | market | `return` | 0.15 | 35 |
| traded volume | market | `volume` | 100000 | 10 |
| traded volume | market | `volume` | 1000000 | 20 |
| volume surge | market | `volumeRatio` | 5 | 10 |
| volume surge | market | `volumeRatio` | 20 | 20 |
| news coverage | catalyst | `newsOutlets6h` | 1 | -20 |
| news coverage | catalyst | `newsOutlets6h` | 3 | -30 |
| 8-K filing | catalyst | `filings24h` | 1 | -20 |
| catalyst before the move | catalyst | `catalystPrecededMove` | 1 | -15 |
| organic crowd | catalyst | `organicCrowd` | 5 | -65 |

The positive maximum is 85 (social) + 75 (market) = 160, so many signals together saturate at 100. The largest catalyst reduction
is 30 + 20 + 15 + 65 = 130 (65 once the opt-in pump-and-dump shape or stale news turns the news rows off). Not scored: `mentions`, `trades`, `volatility`, `dollarVolume`, `minutesSinceCatalyst` and the
`item.<code>` counts. The flag's catalyst check (`found`, and the item codes shown) comes from `minutesSinceCatalyst`
and the `item.<code>` features.

`organicCrowd` is the number of organic mentions in the last hour (12 back-to-back 5 minute windows): mentions from
established accounts, in their own words, not promotional and not from multi-ticker pushers. At 5 or more it takes 65
points, which keeps a move that a crowd of ordinary accounts is talking about, such as a meme rally, under the flag
level whatever the market terms say. It counts those accounts whatever share of the chatter they are: a real rally
draws copied posts and new accounts too, and a first version that stopped counting at 10% marked chatter still flagged
most rallies with 10 to 50% of it. A coordinated pump has next to no ordinary posters, so it keeps its points. The
trade-off: a pump that also draws 5 or more ordinary posters in the hour, or that is coordinated off the platform
while ordinary accounts talk about it, is held under the level while that chatter lasts.

The new-account and copied-post rows start at half the window's posts (0.5, then 0.8 for the higher row). At 0.3 a
rally with some copied hype earned them on top of the mention surge and reached the level on chatter alone; a
coordinated push is close to all new accounts and copied text.

**Pump-and-dump shape (opt-in, `pipeline.dump-shape: true`).** News and filings lower the score because a real
catalyst explains a move, but a pump can bring its own press release. With the setting on, when the last hour shows a run-up of at least 20% (`runUp60`, from the lowest close of
the 12 windows to the highest one after it) and has given back at least half of it since (`giveBack60`), the news
coverage, 8-K filing and catalyst-before-the-move rows stop counting, and the flag lists "gave back the run-up"
(0 points) instead. A stock repriced by news holds its gain; a pump with a press release spikes and collapses. The
organic crowd row still counts. It is off by default because on fresh replay seeds it caught 35 of 60 press-release
pumps (6 without it) but also flagged 37 of 60 news moves that faded, and it catches those pumps after the peak (a
median 17 to 32 minutes after). A real news move that gives back half its gain within the hour is scored as if it had
no news. See docs/ml/pump-detection-findings.md.

**Stale news (opt-in, `pipeline.stale-news: true`).** A story moves a stock soon after it lands. With the setting on,
each table checks how old the latest catalyst was when its span began: once `minutesSinceCatalyst` is at least the
span plus 20 minutes (25 for the window's own table, 50 for the 30 minute table, 80 for the 60 minute one), that
table's news coverage, 8-K filing and catalyst-before-the-move rows stop counting, and the flag lists "move started
after the news" (0 points). A new story resets the clock. The organic crowd row still counts. On fresh replay seeds it
caught 32 of 40 press-release pumps (11 without it), 28 of them before the peak, and flagged 3 of 40 news moves and 1
of 40 fading ones. On a seed where news moves take up to an hour to peak, it flagged 12 of 20 of them. So it is off
by default: a real stock that keeps climbing for an hour after good news is scored as if it had none. See docs/ml/pump-detection-findings.md.

Each flag from `rules-v1` or `anomaly-v1` lists its fired rules in `evidence.rules`: one entry per term, from the row that counted, with the feature, the measured value, the threshold and the points. The points add up to the score before it is kept between 0 and 100. Other models leave the list empty.

`mentionRatio` is mentions divided by a rolling per-ticker baseline once an hour of history with mentions exists,
otherwise by a fixed one (`pipeline.baseline-mentions-per-minute` times the window minutes). `volumeRatio` is 1 until
there is an hour of history with trades. A ticker that traded all week with no posts therefore compares its first post
with the fixed baseline, not with a rate of zero.

`promoShare` is the share of the window's scored posts that the promo classifier (`python -m pumpml promo --tfidf`)
calls promotional, at probability 0.5 or more. It is 0 when no post was scored, which is the default: the Bluesky
connector scores posts only when `pumpwatch.sources.bluesky.promo-model` points at a model.json on your machine. The
classifier was trained on crypto pump-group messages, so treat it as a weak signal on stock posts until it has been
checked on them.

`campaignShare` is the share of the window's mentions whose author also pushed at least 2 other watchlist tickers in
the 24 hours before. One account pushing several tickers in a day is a common pattern in promotion campaigns; a fan of
one stock does not count.

## 30 and 60 minute views

A pump that climbs slowly can stay under the flag level in every 5 minute window, because the market terms alone add
at most 40 without the price jump. So `rules-v1` also scores each 5 minute window against a 30 and a 60 minute view of
the market: the 6 (or 12) back-to-back 5 minute windows ending 0, 5, 10, ... minutes earlier, with their returns
compounded (`return30`, `return60`), volume ratios averaged (`volumeRatio30`, `volumeRatio60`) and volume summed
(`volume30`, `volume60`). A missing window counts as no move, a ratio of 1 and no volume. The window is scored three
times, with the 5 minute market rows above, then the 30 minute rows below, then the 60 minute rows, and the highest
score counts. The social and catalyst rows are the same in all three. The flag lists the fired rules of the score that
counted. `pipeline.long-view: false` scores the 5 minute window only. `anomaly-v1` does not use the longer views.

| Term | Group | Feature | At least | Points |
| --- | --- | --- | --- | --- |
| price jump over 30 min | market | `return30` | 0.05 | 20 |
| price jump over 30 min | market | `return30` | 0.15 | 35 |
| traded volume over 30 min | market | `volume30` | 100000 | 10 |
| traded volume over 30 min | market | `volume30` | 1000000 | 20 |
| volume surge over 30 min | market | `volumeRatio30` | 5 | 10 |
| volume surge over 30 min | market | `volumeRatio30` | 20 | 20 |
| price jump over 60 min | market | `return60` | 0.05 | 20 |
| price jump over 60 min | market | `return60` | 0.15 | 35 |
| traded volume over 60 min | market | `volume60` | 100000 | 10 |
| traded volume over 60 min | market | `volume60` | 1000000 | 20 |
| volume surge over 60 min | market | `volumeRatio60` | 5 | 10 |
| volume surge over 60 min | market | `volumeRatio60` | 20 | 20 |

On the synthetic replay in [detection-benchmark.md](detection-benchmark.md) the longer views catch slow pumps the 5
minute window misses. They also score news-driven moves higher, so they depend on the news and filing feeds being on.

## Anomaly table (`anomaly-v1`)

For use before labels exist. FeatureStage keeps a running mean and spread of nine features per ticker and window
length in a changelog-backed store (`anomaly-history`) and adds `z.<feature>` = (value - mean) / spread to the
features it emits, once a feature has 30 observations (earlier windows have no `z.` values and score nothing). The
spread is floored at 5% of the mean and z is capped at 10. Each window is judged against the history before it.
The catalyst rows are the same as above.

| Term | Group | Feature | At least | Points |
| --- | --- | --- | --- | --- |
| mention surge | social | `z.mentionRatio` | 3 | 20 |
| mention surge | social | `z.mentionRatio` | 5 | 35 |
| broad chatter | social | `z.distinctAuthors` | 3 | 5 |
| broad chatter | social | `z.distinctAuthors` | 5 | 10 |
| new accounts | social | `z.newAccountShare` | 3 | 5 |
| new accounts | social | `z.newAccountShare` | 5 | 10 |
| copied posts | social | `z.duplicateShare` | 3 | 5 |
| copied posts | social | `z.duplicateShare` | 5 | 10 |
| price jump | market | `z.return` | 3 | 20 |
| price jump | market | `z.return` | 5 | 35 |
| traded volume | market | `z.volume` | 3 | 10 |
| traded volume | market | `z.volume` | 5 | 20 |
| volume surge | market | `z.volumeRatio` | 3 | 10 |
| volume surge | market | `z.volumeRatio` | 5 | 20 |
| news coverage | catalyst | `newsOutlets6h` | 1 | -20 |
| news coverage | catalyst | `newsOutlets6h` | 3 | -30 |
| 8-K filing | catalyst | `filings24h` | 1 | -20 |
| catalyst before the move | catalyst | `catalystPrecededMove` | 1 | -15 |
| organic crowd | catalyst | `organicCrowd` | 5 | -65 |

Overlapping hopping windows are not independent samples, so the history understates the true spread and z-scores run
high; that is why the z thresholds are 3 and 5 rather than the textbook values.

## Buy bursts (opt-in, `pipeline.buy-bursts`)

Off by default. When on, every table above (the window's own and the 30 and 60 minute ones) also scores these rows,
but only while the 5 minute window's `return` is above 0. `bursts` counts the milliseconds in the window with at least
two trade prints, which is what one marketable order looks like when it fills at several prices or venues at once.
`burstRatio` compares that count with the mean per window over the hour before (at least one burst per window, and 1
until half of that hour's windows exist; see `LongView`). On public crypto pumps the rush-order count did most of the
detecting (docs/ml/public-datasets.md). On stocks, trading firms' sweeps look the same, so it is untested there; run
`pumpml trades-bench` on your machine before turning it on.

| Term | Group | Feature | At least | Points |
| --- | --- | --- | --- | --- |
| buy bursts | market | `burstRatio` | 5 | 10 |
| buy bursts | market | `burstRatio` | 20 | 20 |

## Contributors (occlusion)

Contributors on a flag come from feature-group occlusion, the same for either scorer and for any later model: the
window is scored again with one group reset to quiet (social, market or catalyst), and the drop is that group's
contribution. Quiet means 0, except `volumeRatio` = 1 and `minutesSinceCatalyst` = 1440, and `z.` and `item.` values
removed. Groups with no effect are left out; the rest are sorted by size of effect, largest first. A catalyst group
that lowered the score has a negative contribution. Contributions need not sum to the score (the cap and the floor
make the scorer non-additive).

## Health and stale sources

- `ScorerHealth` (Actuator `health` and Micrometer `pumpwatch.scorer.scored`, `.dropped`, `.stale`) reports the model
  version, windows scored, unreadable inputs dropped, and scores that carried a stale-source marker.
- Each connector publishes its health every 15 seconds to the `source-health` topic (key = connector name, value =
  `SourceHealth`). The scorer keeps the latest report per source in a global store. When a source's latest report is
  unhealthy and its unhealthy spell began at least `pipeline.stale-after` (default 5 minutes) before the window end,
  the score's `staleSources` contains the connector name (`bluesky` for social features, `alpaca` for market). Scoring
  continues from the other sources.
