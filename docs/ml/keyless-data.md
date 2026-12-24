# Real-data checks without Alpaca keys

December 2026. The real-data checks (`real-fetch`, then `real-bench`) used to need Alpaca keys. They now get their data
from Yahoo Finance through [yfinance](https://github.com/ranaroussi/yfinance) by default, with no keys. Alpaca stays as
an optional source (`--source alpaca`) and nothing asks for its keys unless you pick it.

## Sources

| Source | What it gives the checks | Keys | Terms | Used |
| --- | --- | --- | --- | --- |
| Yahoo Finance via yfinance 1.9.0 | daily bars for any date; one-minute bars for the last 30 days; recent headlines per ticker | none | yfinance is Apache-2.0 and not made or endorsed by Yahoo. The data is Yahoo's, for personal, non-commercial use under Yahoo's terms, so it stays in the gitignored `ml/data/` and is never committed or served | **default** |
| Alpaca market data | minute bars, news and trade prints with milliseconds | yours | Alpaca's market data terms | optional, and the only source of trade prints |
| Stooq, SEC EDGAR, Nasdaq halts, Binance and Coinbase public data | daily bars, filings, halts, crypto trades | none | public | not used: none of these is reachable from the cloud machine either, and Yahoo already covers bars and news |

## What each check can measure on Yahoo data

- **Dump signal** (`PIPELINE_SIGNALS_DUMP_ENABLED`): checked on daily bars for every episode Yahoo still lists. A day
  fires when its high is at least 30% over the last close and its close is at least 25% under that high, which is a
  stricter version of the minute rule (the close is a trade after the high). `real-bench` uses the daily bars whenever
  `data/bars/daily.csv` exists; the decision rule in market-signals.md is unchanged.
- **Market rules** (bars-bench): need one-minute bars, which Yahoo keeps for 30 days, so only episodes from the last
  month score. The labeled episodes run from 2017 to October 2026, so expect few or none until new ones are added.
- **Stale news** (`pipeline.stale-news`): Yahoo's recent headlines for the watchlist, and one-minute bars for each news
  day within the last 30 days. Only each story's id, ticker, time and publisher are kept. Yahoo returns a few dozen
  recent stories per ticker, fewer than Alpaca's 30 days, so the verdict rests on fewer stories.
- **Buy bursts** (`pipeline.buy-bursts`): need every trade print with its millisecond. No free keyless source has
  that, so this check stays "not measured" unless you choose `--source alpaca`.
- Tickers Yahoo no longer lists, including many old OTC pump cases, come back empty and are listed in `coverage.json`.

## Running it

```
cd ml
pip install -r requirements-yahoo.txt
WATCHLIST=GME,AMC,TSLA python -m pumpml real-fetch
python -m pumpml real-bench
```

## From the cloud machine

The cloud machine that builds PumpWatch cannot reach Yahoo, Stooq, SEC EDGAR, Nasdaq or the crypto exchanges: its
network settings refuse those hosts, as they did for every earlier check. So the keyless run has not been done there,
and there are no keyless verdicts yet. The commands above run on any computer with an internet connection, with no keys.
