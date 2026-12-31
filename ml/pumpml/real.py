"""The real-data checks in two commands. No keys needed: data comes from Yahoo Finance by default (pumpml/yahoo.py).

`python -m pumpml real-fetch` runs bars-fetch and news-fetch from Yahoo. Trade prints (for the buy-burst check) have no
free keyless source, so trades-fetch runs only with `--source alpaca`, which uses Alpaca keys from the environment
(never printed); that path is optional.
`python -m pumpml real-bench` runs bars-bench, dump-bench, trades-bench and news-bench on whatever has been fetched and
writes one report, ml/data/real-bench/report.md (and report.json), that opens with the verdict for each opt-in setting.
Each check keeps its own decision rule (docs/ml/buy-bursts.md, docs/ml/stale-news.md, docs/ml/market-signals.md); this
module only runs and collects them.
"""
import json
import os
from pathlib import Path

from . import bars, dump, labels, news, trades

DEFAULT_REPORT = Path(__file__).resolve().parents[1] / "data" / "real-bench"


def _need_keys():
    if not os.environ.get("ALPACA_KEY_ID") or not os.environ.get("ALPACA_SECRET_KEY"):
        raise SystemExit("set ALPACA_KEY_ID and ALPACA_SECRET_KEY in your environment (see .env.example), e.g.\n"
                         "  set -a; . ../.env; set +a")


def fetch(trade_days=trades.DAYS, news_days=news.DAYS, symbols=None, bars_dir=bars.DEFAULT_OUT,
          trades_dir=trades.DEFAULT_OUT, news_dir=news.DEFAULT_OUT, log=print, source="yahoo"):
    """Fetches what the benches read. A step that fails is reported and the next one still runs."""
    alpaca = source == "alpaca"
    if alpaca:
        _need_keys()
    else:
        from . import yahoo
    eps = labels.load(None)
    done = {}
    log(f"1/3 bars around every labeled episode ({source})")
    try:
        cov = bars.fetch(eps, bars_dir) if alpaca else yahoo.fetch_bars(eps, bars_dir)
        done["bars"] = f"{sum(1 for c in cov if c.get('bars'))} of {len(cov)} episodes returned minute bars"
        if not alpaca:
            done["bars"] += f", {sum(1 for c in cov if c.get('daily_bars'))} daily bars"
    except Exception as e:  # noqa: BLE001 - keep going; the summary says what failed
        done["bars"] = f"failed: {type(e).__name__}"
    log(f"    {done['bars']}")
    log(f"2/3 trade prints, {trade_days} days per episode")
    if not alpaca:
        done["trades"] = "skipped: no free keyless source has trade prints; --source alpaca uses your Alpaca keys"
    else:
        try:
            cov = trades.fetch(eps, trades_dir, days=trade_days, bars_csv=Path(bars_dir) / "bars.csv",
                               progress=trades.per_day_progress)
            done["trades"] = f"{sum(1 for c in cov if c['prints'])} of {len(cov)} episodes returned trades"
        except Exception as e:  # noqa: BLE001
            done["trades"] = f"failed: {type(e).__name__}"
    log(f"    {done['trades']}")
    syms = [s for s in (symbols or os.environ.get("WATCHLIST", "")).split(",") if s.strip()]
    log(f"3/3 news for {len(syms)} watchlist symbols, {news_days} days")
    if not syms:
        done["news"] = "skipped: set WATCHLIST in your environment or pass --symbols"
    else:
        try:
            fetch_news = news.fetch if alpaca else yahoo.fetch_news
            cov = fetch_news(syms, news_dir, days=news_days)
            done["news"] = f"{cov['stories']} stories, bars for {sum(1 for d in cov['days'] if d.get('bars'))} news days"
        except Exception as e:  # noqa: BLE001
            done["news"] = f"failed: {type(e).__name__}"
    log(f"    {done['news']}")
    return done


def bench(bars_dir=bars.DEFAULT_OUT, trades_dir=trades.DEFAULT_OUT, news_dir=news.DEFAULT_OUT,
          out_dir=DEFAULT_REPORT, episodes=None) -> dict:
    """Runs each bench whose input exists and writes report.md and report.json under out_dir."""
    eps = episodes if episodes is not None else labels.load(None)
    results, sections = {}, []
    b = Path(bars_dir) / "bars.csv"
    if b.exists():
        results["bars"] = bars.bench(b, eps)
        sections.append(("Market rules on real minute bars (bars-bench)", bars.markdown(results["bars"])))
    daily = Path(bars_dir) / "daily.csv"
    if daily.exists() or b.exists():
        # daily bars cover every episode; minute bars only those Yahoo still has (or Alpaca's)
        src = daily if daily.exists() else b
        results["dump"] = dump.bench(src, eps)
        kind = "daily" if src == daily else "minute"
        sections.append((f"Dump signal on real {kind} bars (dump-bench)", dump.markdown(results["dump"])))
    t = Path(trades_dir) / "minutes.csv"
    if t.exists():
        results["trades"] = trades.bench(t, eps)
        sections.append(("Buy bursts on real trade prints (trades-bench)", trades.markdown(results["trades"])))
    n, nb = Path(news_dir) / "news.csv", Path(news_dir) / "bars.csv"
    if n.exists() and nb.exists():
        results["news"] = news.bench(n, nb)
        sections.append(("Stale news on real news moves (news-bench)", news.markdown(results["news"])))
    verdicts = {
        "pipeline.buy-bursts": results["trades"]["decision"] if "trades" in results
        else "not measured: needs trade prints, which only the optional Alpaca path has (real-fetch --source alpaca)",
        "pipeline.stale-news": results["news"]["decision"] if "news" in results
        else "not measured: run real-fetch (news) first",
        "PIPELINE_SIGNALS_DUMP_ENABLED": results["dump"]["decision"] if "dump" in results
        else "not measured: run real-fetch (bars) first",
    }
    if "bars" in results:
        bc = results["bars"]["by_class"]
        verdicts["market rules"] = ", ".join(f"{c} {v['flagged']} of {v['episodes_with_bars']} flagged"
                                             for c, v in bc.items()) or "no episode had bars"
        verdicts["opening hour baseline (#202)"] = results["bars"]["opening_hour"]["decision"]
    else:
        verdicts["market rules"] = "not measured: run real-fetch (bars) first"
        verdicts["opening hour baseline (#202)"] = "not measured: run real-fetch (bars) first"
    report = {"verdicts": verdicts, **results}
    md = ["# Real-data benchmark", "", "Each opt-in setting stays off unless its line below says turn on.", ""]
    md += [f"- **{k}:** {v}" for k, v in verdicts.items()]
    for title, body in sections:
        md += ["", f"## {title}", "", body]
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    (out / "report.json").write_text(json.dumps(report, indent=1, default=str), encoding="utf-8")
    (out / "report.md").write_text("\n".join(md) + "\n", encoding="utf-8")
    report["markdown"] = "\n".join(md)
    report["written_to"] = str(out / "report.md")
    return report
