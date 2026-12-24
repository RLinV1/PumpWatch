"""The flags' track record against ordinary stocks, for the owner's machine.

`python -m pumpml outcomes-report` reads the live track record from your own API (GET /api/v1/outcomes/summary,
through the local proxy by default) and compares each score band with how often ordinary stocks do the same thing:
the control episodes' minute bars that bars-fetch saved, measured the way the pipeline's outcome stage measures a flag.
It answers the two questions in docs/ml/flag-outcomes.md: do flags dump or fall more often than ordinary stocks, and
do the higher bands do so more often than 60 to 79?

Base rate: for every trading day of every control episode with bars, the last bar of the day stands in for a flag.
Its price is the "price at flag"; the horizon price is the first bar at or after the horizon (the last bar if none
comes); the peak is the highest close in between. Dumped means the horizon price is 25% or more under that peak, and
fell means a return of -10% or worse, as in FlagOutcome.
"""
import json
import urllib.request
from pathlib import Path

import numpy as np
import pandas as pd

from .bars import NY
from .crypto_bench import wilson

DUMP_DRAWDOWN = -0.25  # FlagOutcome.DUMP_DRAWDOWN
FELL = -0.10
HORIZONS = (60, 1440, 7200)
BANDS = ("60-79", "80-99", "100+")
DEFAULT_API = "http://127.0.0.1"
MIN_FLAGS = 20  # fewer flags in a band than this and its rate is too loose to read


def fetch_summary(api=DEFAULT_API, days=90, opener=urllib.request.urlopen) -> dict:
    """GET /api/v1/outcomes/summary from your own API. Only http(s) URLs are accepted."""
    if not api.startswith(("http://", "https://")):
        raise SystemExit("--api must be an http:// or https:// URL")
    with opener(f"{api.rstrip('/')}/api/v1/outcomes/summary?days={int(days)}", timeout=30) as r:
        return json.loads(r.read().decode("utf-8"))["data"]


def base_rates(bars: pd.DataFrame, episodes, classes=("control",)) -> dict:
    """Per horizon: how many control ticker-days were measured, and how many dumped or fell, as a flag would be."""
    out = {h: {"days": 0, "dumped": 0, "fell": 0} for h in HORIZONS}
    if bars.empty:
        return out
    for ep in (e for e in episodes if e["class"] in classes):
        g = bars[bars["ticker"] == ep["ticker"]].sort_values("timestamp")
        if g.empty:
            continue
        t = g["timestamp"].to_numpy()
        close = g["close"].to_numpy(float)
        day = g["timestamp"].dt.tz_convert(NY).dt.date.to_numpy()
        s, e = pd.Timestamp(ep["start"]).date(), pd.Timestamp(ep["end"]).date()
        last = np.flatnonzero(np.r_[day[1:] != day[:-1], True])  # last bar of each day
        for i in last:
            if not (s <= day[i] <= e):
                continue
            for h in HORIZONS:
                j = int(np.searchsorted(t, t[i] + np.timedelta64(h, "m"), side="left"))
                if j >= len(t):
                    continue  # the bars end before the horizon: not measured, as a flag still waiting
                peak = max(close[i:j + 1].max(), close[i])
                ret = close[j] / close[i] - 1
                o = out[h]
                o["days"] += 1
                o["dumped"] += int(close[j] / peak - 1 <= DUMP_DRAWDOWN)
                o["fell"] += int(ret <= FELL)
    return out


def report(summary: dict, base: dict) -> dict:
    """Per horizon and band: rates with 95% intervals next to the base rate, then the two verdicts."""
    rows = []
    for b in summary.get("bands", []):
        h, n = b["horizonMinutes"], b["flags"]
        bh = base.get(h) or base.get(str(h)) or {"days": 0, "dumped": 0, "fell": 0}
        rows.append({"horizon_minutes": h, "band": b["band"], "flags": n, "dumped": b["dumped"],
                     "dumped_ci": wilson(b["dumped"], n), "fell": b["fellTenPercent"], "fell_ci": wilson(b["fellTenPercent"], n),
                     "median_return": b["medianReturn"],
                     "base_days": bh["days"], "base_dumped_rate": round(bh["dumped"] / bh["days"], 4) if bh["days"] else None,
                     "base_fell_rate": round(bh["fell"] / bh["days"], 4) if bh["days"] else None})
    return {"days": summary.get("days"), "rows": rows, "verdicts": verdicts(rows)}


def verdicts(rows) -> dict:
    """At 5 days: is any band clearly above ordinary stocks, and do the higher bands do worse than 60 to 79?"""
    five = {r["band"]: r for r in rows if r["horizon_minutes"] == 7200}
    if not five:
        return {"above_ordinary_stocks": "undecided: no flag has reached its 5 day horizon yet",
                "higher_bands_worse": "undecided: no flag has reached its 5 day horizon yet"}
    enough = [r for r in five.values() if r["flags"] >= MIN_FLAGS]
    if not enough:
        above = f"undecided: no band has {MIN_FLAGS} flags at 5 days yet"
    elif enough[0]["base_fell_rate"] is None:
        above = "undecided: no control bars to compare with; run bars-fetch first"
    else:
        clear = [r["band"] for r in enough if r["fell_ci"][0] > r["base_fell_rate"]]
        above = (f"yes: in band {', '.join(clear)} the share that fell 10% or more is above ordinary stocks' "
                 f"{enough[0]['base_fell_rate']:.1%} even at the low end of its interval" if clear else
                 f"no: no band's fall rate is clearly above ordinary stocks' {enough[0]['base_fell_rate']:.1%}")
    low, highs = five.get("60-79"), [five[b] for b in ("80-99", "100+") if b in five]
    if not low or not highs or low["flags"] < MIN_FLAGS or all(h["flags"] < MIN_FLAGS for h in highs):
        worse = f"undecided: needs {MIN_FLAGS} flags at 5 days in 60-79 and in a higher band"
    else:
        h = max((h for h in highs if h["flags"] >= MIN_FLAGS), key=lambda r: r["flags"])

        def rate(r):
            return r["fell"] / r["flags"]
        worse = (f"yes: band {h['band']} fell 10% or more {rate(h):.0%} of the time against {rate(low):.0%} for 60-79"
                 if h["fell_ci"][0] > rate(low) else
                 f"not shown: band {h['band']} fell {rate(h):.0%} of the time against {rate(low):.0%} for 60-79, "
                 "within noise")
    return {"above_ordinary_stocks": above, "higher_bands_worse": worse}


def markdown(r: dict) -> str:
    lines = [f"Flags from the last {r['days']} days. Ordinary stocks: the control episodes' days, measured the same way.",
             "", ("| Horizon | Band | Flags | Dumped | Fell 10%+ | 95% interval | Ordinary stocks fell 10%+ | Ordinary stocks dumped "
              "| Median return |"), "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for x in r["rows"]:
        known = x["base_fell_rate"] is not None
        fell = f"{x['base_fell_rate']:.1%} of {x['base_days']} days" if known else "n/a"
        dumped = f"{x['base_dumped_rate']:.1%}" if known else "n/a"
        lines.append(f"| {x['horizon_minutes']} min | {x['band']} | {x['flags']} | {x['dumped']} | {x['fell']} "
                     f"| {x['fell_ci'][0]:.0%} to {x['fell_ci'][1]:.0%} | {fell} | {dumped} | {x['median_return']:+.1%} |")
    lines += ["", f"- Above ordinary stocks: {r['verdicts']['above_ordinary_stocks']}.",
              f"- Higher bands worse than 60-79: {r['verdicts']['higher_bands_worse']}."]
    return "\n".join(lines)


def run(api, days, bars_csv, episodes, out, summary_file=None):
    summary = json.loads(Path(summary_file).read_text(encoding="utf-8"))["data"] if summary_file else fetch_summary(api, days)
    if Path(bars_csv).exists():
        bars = pd.read_csv(bars_csv)
        bars["timestamp"] = pd.to_datetime(bars["timestamp"], utc=True)
    else:
        bars = pd.DataFrame(columns=["ticker", "timestamp", "close"])
    r = report(summary, base_rates(bars, episodes))
    Path(out).parent.mkdir(parents=True, exist_ok=True)
    Path(out).write_text(json.dumps(r, indent=1, default=str), encoding="utf-8")
    print(markdown(r))
    return r
