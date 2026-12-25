# Buy bursts: an opt-in trade input, and how to test it on real stock trades

## Short answer

- The pipeline now counts **bursts**: milliseconds in which at least two trade prints land. One marketable order that
  fills at several prices or venues at once looks like that. `LongView` turns the count into `burstRatio`, this
  window's bursts against the mean over the hour before, and an opt-in rule (`pipeline.buy-bursts`, off by default)
  adds 10 points at a ratio of 5 and 20 points at 20, only while the 5 minute price is up. The rows are in
  [rule-scorer.md](rule-scorer.md#buy-bursts-opt-in-pipelinebuy-bursts).
- **On real crypto pumps the same idea did most of the work.** In [public-datasets.md](public-datasets.md), the
  rush-order count alone caught 119 of 124 held-out Binance pumps, and adding it to the price + volume rule took that
  rule from 113 to 117 (+3.2 points, 95% interval −0.8 to 8.1).
- **On stocks it is untested.** The cloud machine cannot reach stock trades (Alpaca needs your keys), and the synthetic
  replay cannot test it: its tapes put one print in each 15 second slot, so no millisecond ever has two prints. A
  replay of 47,666 windows (4 per scenario, seed 7) had zero bursts in every window and wrote byte-identical results
  with the rule on and off.
- **What to do:** run the two commands below on your machine. They pull Alpaca trade prints for a few days of every
  labeled episode and score them with and without the burst rows. Keep the input off unless it adds pumps without
  adding flags on control and hype tickers.

## What is counted, and how it differs from the crypto data

| | Crypto rush orders (La Morgia 2020) | PumpWatch bursts |
| --- | --- | --- |
| Unit | buy trades sharing one millisecond | trade prints sharing one millisecond |
| Side | buys only (Binance marks the aggressor) | both sides; Alpaca stock prints carry no side, so the rule only counts while the price is up |
| Compared with | moving statistics over the last hour | mean bursts per 5 minute window over the hour before, at least 1 |
| Venue | one exchange | the Alpaca feed you use (`ALPACA_FEED`): IEX on the free plan, SIP on the paid one |

The second row is the main risk. On stocks, trading firms sweep several venues at once all day, so bursts are common
on liquid tickers whether or not anything is wrong. Comparing with the ticker's own last hour is meant to cancel that
out, and the price gate is meant to drop sell-side bursts, but neither has been checked on real stock trades.

On the free IEX feed only a small share of all prints arrive, so bursts are rarer than on SIP. The pipeline reads the
same feed you configure, so the test measures what the live pipeline would see.

## Run it on your machine

This is the one real-data check that still needs Alpaca: it needs every trade print with its millisecond, which no
free keyless source has ([keyless-data.md](keyless-data.md)). It is optional, and the setting simply stays off without
it. With your Alpaca keys in `.env` (read from the environment, never printed or written):

```
cd ml
set -a; . ../.env; set +a
python -m pumpml bars-fetch --source alpaca        # optional: lets trades-fetch pick each episode's busiest days
python -m pumpml trades-fetch --days 5             # writes data/trades/minutes.csv and data/trades/coverage.json
python -m pumpml trades-bench --out data/trades/report.json
```

- `trades-fetch` prints one line per ticker and day. Raw prints are not kept: each minute is reduced to first, last,
  high and low price, volume, print count and burst count, so the file stays small. Everything goes under the
  gitignored `ml/data/`.
- Which days: with `data/bars/bars.csv` present, the `--days` busiest days of each episode by dollar volume, the same
  rule for every class; otherwise the first trading days of the window. Use `--class pump --class control` to limit
  the run, and `--bars` to point at another bars file.
- A day with more than 500,000 prints is cut at that point and counted in `coverage.json` as truncated.
- Alpaca covers US-listed stocks only, so OTC pump tickers come back empty, as with bars.

## Reading the report

`trades-bench` prints one row per label class:

- **Flagged without / with:** episodes with at least one window at the flag level (60), with today's market terms and
  with the burst rows added.
- **New:** episodes that flag only with the burst rows.
- **Flag windows a day, without / with:** how often each class flags per fetched trading day. On control and
  hype episodes, every flag is a false alarm.
- **Burst windows a day:** windows with `burstRatio` of 5 or more while the price is up, which is when the rule adds
  points.

A rule written before any stock data was seen, so the run stays a test: turn `pipeline.buy-bursts` on only if the
new pump episodes are at least twice the new control and hype episodes combined, and control flag windows a day rise
by less than 0.1 (and at least one pump newly flags). `trades-bench` and `real-bench` print this verdict. News movers that newly flag are not wrong in themselves (the news rules hold them down live), but
note how many. Do not move the 5 and 20 thresholds to fit this run; if they look wrong, change them, then test on
episodes that were not in this run.

## Limits

- Market data only: no posts, news or filings, so like `bars-bench` this measures the market half of the detector.
- Windows are tumbling 5 minute blocks; the pipeline's hop every 15 seconds, so a live alert can come a little earlier.
- Each fetched day starts with no history, so `burstRatio` stays at 1 for its first half hour.
- The label set is small (62 pump, 25 news mover, 20 hype, 20 control episodes), many pump windows run for months,
  and many pump tickers are OTC. Expect wide error bars; the report gives counts so they can be read as such.
