# Market signals: hype, unusual flow, run-ups and options

December 2026. Signals are alerts that sit beside the pump flags. They never change a score or a flag. A flag says
"this looks like a pump"; a signal says "something unusual is happening in this stock" and leaves the judgement to the
reader. They are written to the `signals` topic, stored by the API in `api_signals`, and read with
`GET /api/v1/signals?ticker=&kind=&limit=`.

## The signals

| Kind | Fires when | Source |
| --- | --- | --- |
| `hype` | At least 5 ordinary accounts are driving the chatter (the 60 minute `organicCrowd` value) and the price is up at least 10% over the hour. This is the meme rally that the organic crowd rule keeps from being flagged as a pump. | 5 minute features |
| `unusual-volume` | The last hour traded at least 5 times the stock's own usual hourly pace (`volumeRatio60`) and at least $100K changed hands in that hour. | 5 minute features |
| `block-trade` | One trade worth at least $500K that is also at least 1% of a normal day for that stock (the average of up to 20 known days, needing 5). With no history, $1M or more. | Trades |
| `run-up-day` | The price is at least 15% above the previous close. | Trades, daily bars |
| `run-up-week` | At least 30% above the close 5 sessions ago. | Trades, daily bars |
| `run-up-month` | At least 50% above the close 21 sessions ago. | Trades, daily bars |
| `unusual-options` | Any of: calls traded at least 3 times the last session (and at least 1,000); one contract traded at least 2 times its open interest (and at least 500); calls outnumber puts 4 to 1 (with at least 2,000 calls). | Option chain summaries |
| `dump` (opt-in, off by default) | Today's high was at least 30% above the previous close, and a trade of $2,000 or more is now at least 25% below that high: the second half of a pump and dump, when holders are left with the loss. Turn on with `PIPELINE_SIGNALS_DUMP_ENABLED=true`. It stays off until real bars show how often ordinary stocks do this: `python -m pumpml dump-bench` (also part of `real-bench`) gives the verdict, by the rule in "Turning on the dump signal" below. | Trades, daily bars |

Each signal carries a plain summary ("Up 32% in a week (2026-03-02 close $2.10, now $2.77)") and the numbers behind it.
`hype` and `unusual-volume` wait an hour before firing again for the same stock. Run-ups, blocks and options fire at
most once per kind per New York trading day. Run-ups only count a trade worth at least $2,000, so one odd lot can't
raise them.

All thresholds are in `pipeline.signals.*` (`SignalConfig`), and `PIPELINE_SIGNALS_ENABLED=false` turns the stage off.
They were set by judgement, not fitted to the benchmark below.

## Data sources

- **Trades** come from the existing tick sources. Without daily bars, the stage builds each day's close and dollar
  volume from the trades it saw, so week and month run-ups start working after 5 and 21 sessions of running.
- **Daily bars** (optional) come from the new `alpaca-signals` connector, which backfills 45 days once a day, so
  run-ups work from the first day. The default `iex` feed only covers IEX trades, so day sizes are partial; the paid
  `sip` feed is complete.
- **Options** come from the same connector: open interest once a day from the option contracts endpoint, and each
  contract's day volume and price every 15 minutes during market hours from the option snapshots endpoint. The default
  `indicative` feed is free and delayed 15 minutes, and its summaries say so. The live `opra` feed needs a paid
  Alpaca subscription.
- The connector is off by default (`ALPACA_SIGNALS_ENABLED=false`) and needs your Alpaca keys, which stay on your
  machine. It watches at most `ALPACA_SYMBOL_LIMIT` (30) tickers and stays under 40 requests a minute.

## Benchmark

The replay benchmark (`DetectionBenchmarkTest`) now counts which signals fired on day 1 of each episode. Options data is
not simulated, so `unusual-options` is only covered by unit tests with sample Alpaca responses. Run-ups over a week or
a month cannot fire in a two-day replay either.

Fresh seeds 2 to 4, 10 episodes per scenario each, so 30 per row. Counts are episodes where the signal fired at least
once on day 1. The unusual-volume counts are from before overlapping windows were filtered out.
A fresh replay is needed to measure the corrected rule.

These counts were measured before a Dec 23, 2026 fix: the hour's dollar volume summed every overlapping 5 minute
window (they hop every 15 seconds), so it counted each dollar about 20 times. The `unusual-volume` column may be
lower once the replay is run again; the other columns are unaffected.

| Scenario | n | hype | unusual-volume | block-trade | run-up-day |
| --- | ---: | ---: | ---: | ---: | ---: |
| Fast pump | 30 | 0 | 30 | 27 | 30 |
| Slow pump | 30 | 0 | 30 | 7 | 30 |
| Social pump | 30 | 0 | 30 | 27 | 28 |
| Press-release pump | 30 | 0 | 30 | 18 | 29 |
| Meme rally | 30 | 29 | 30 | 8 | 26 |
| Messy meme rally | 30 | 29 | 30 | 9 | 23 |
| News move | 30 | 0 | 30 | 20 | 28 |
| News move, feeds off | 30 | 0 | 30 | 22 | 30 |
| News move that fades | 30 | 0 | 30 | 17 | 30 |
| Earnings gap | 30 | 0 | 18 | 20 | 18 |
| Volatile day | 30 | 0 | 0 | 30 | 1 |
| Thin prints | 30 | 0 | 1 | 0 | 2 |
| Quiet day | 30 | 0 | 0 | 0 | 2 |

What this shows:

- **Hype does what it was built for.** It fired on 58 of 60 meme rallies (clean and messy) and on none of the other
  330 episodes, pumps included. Pumps in the replay are pushed by new or coordinated accounts, so they never build an
  organic crowd. On real data the line between the two will be blurrier.
- **Day run-ups fired on almost every big move**, pumps and real news alike, and on at most two quiet or thin days out of 30.
- **Block trades are not selective in the replay.** Each replay stock has only one earlier day, so the no-history rule
  ($1M in one trade) is the one that applies, and the scripted volatile and earnings days use large prints. With real
  daily bars, a block is compared with the stock's own normal day instead. Treat this row as untested.
- Week and month run-ups and options never fire here, as expected for a two-day replay with no options data.
- The signal stage only reads the existing topics and writes its own, so scores and flags come out the same as before.

## Limits

- Not tested on real market data yet. The thresholds may need tuning once a few weeks of real signals are recorded.
- The options summaries on the free feed are 15 minutes late, and contract volume there is not the full market.
- No holiday calendar: the options poller runs on weekdays 09:35 to 16:15 New York time, holidays included (it just
  finds nothing new).
- `unusual-volume` sums dollar volume from non-overlapping five-minute windows.

## Reproduce

```bash
mvn -B -o -pl pipeline -am test -Dtest=DetectionBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dbench.out=/tmp/bench.csv -Dbench.stress=true -Dbench.perKind=10 -Dbench.seed=2 \
  "-DargLine=-Xmx11g -Djava.io.tmpdir=/dev/shm"
```

The `SIGNALS` table is printed at the end. Keeping the state directory on a memory-backed disk (`/dev/shm`) matters on
machines with slow disk sync: the test driver commits after every record.

## Turning on the dump signal

`python -m pumpml dump-bench` (and `real-bench`, which runs it whenever bars have been fetched) replays the dump rule
on the one-minute bars that `bars-fetch` saved around every labeled episode, from the episode's start to 5 days after
its end, since a dump follows the pump. Bars stand in for trades: the day's high is the running high of the bars so
far, and a bar counts as a $2,000 trade when its close times its volume is $2,000 or more, at its close price. That is a
little more lenient than the pipeline, which needs one trade of that size, so a verdict to keep it off holds; a verdict
to turn it on is worth one look at the episodes it fired on in `data/bars/dump-report.json`.

The rule, written before any stock bar was seen: turn `PIPELINE_SIGNALS_DUMP_ENABLED` on only if it fires on at least
one pump episode, the share of pump episodes it fires on is at least twice the share of control, news-mover and hype
episodes it fires on, and it fires on at most 1 in 100 control trading days. Otherwise keep it off. A turn-on verdict
also needs at least 5 pump episodes and 100 control trading days with bars; with fewer the bench says undecided. Most SEC pump
cases are OTC tickers that Alpaca does not serve, so the pump count may be small; the report says how many had bars.

