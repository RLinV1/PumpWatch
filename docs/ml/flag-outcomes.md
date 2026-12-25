# The flags' track record on live data

December 2026. Every benchmark so far scored the detector on synthetic replays or on crypto pumps. The one measure that
needs neither is what prices did after PumpWatch's own flags. The pipeline's outcome stage has written that to the
`flag-outcomes` topic since #146; the API now stores it (`api_flag_outcomes`) and serves it.

## What is recorded

For each flag, at 1 hour, 1 day and 5 days after it (the first trade at or after that time, or the last price if the
stock stopped trading for 4 days):

- the return from the price at the flag;
- the peak return in between;
- whether the price gave back 25% or more from that peak (`dumped`), which is what follows a pump;
- whether the stock stopped trading first (`noTradeAtHorizon`), as a halted or suspended stock does.

## Reading it

Through the local proxy (port 80 by default):

```
curl -s http://127.0.0.1/api/v1/outcomes/summary?days=90 | jq '.data.bands'
curl -s 'http://127.0.0.1/api/v1/outcomes?ticker=ABC&limit=10' | jq '.data'
```

The summary groups flags by horizon and score band (60 to 79, 80 to 99, 100 or more) with the count, how many dumped,
how many fell 10% or more from the flag price, and the median return and peak.

To put a number on "ordinary stocks", `python -m pumpml outcomes-report` (in `ml/`) reads that summary from your API
and measures the control episodes' minute bars from `bars-fetch` the same way: each control trading day's last bar
stands in for a flag, with its price 1 hour, 1 day and 5 days later and the high in between. It prints each band's
rates with 95% intervals next to the ordinary-stock rates, then two verdicts: whether any band falls 10% or more
clearly more often than ordinary stocks at 5 days, and whether the higher bands do so more often than 60 to 79. Each
waits for 20 flags in a band before it answers. `--summary file.json` reads a saved response instead of calling the API.

What would say the detector works on your watchlist, written before any live outcome was read:

- At 5 days, the share of flags that dumped or fell 10% or more is clearly above what ordinary stocks on the same
  watchlist do in 5 days, and higher in the 80+ bands than in 60 to 79.
- Halted stocks (`noTrade`) show up among the flags; an SEC suspension after a flag is the strongest real label there is.

What would say it does not:

- The higher bands do no better than 60 to 79: the score is not ranking risk.
- Most 5 day returns are flat or up with no dump: the flags are catching ordinary momentum. That points back at the
  open settings (`pipeline.buy-bursts`, `pipeline.stale-news`, the dump signal) and their `real-bench` verdicts.

These rates need a few dozen flags per band before they mean much; with 20 flags, 5 dumps could be anything from 11% to
47%. The record is a description of past flags, not a forecast, and it is not trading advice.
