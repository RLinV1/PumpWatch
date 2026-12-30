"""python -m pumpml train|evaluate|vol-baseline|vol-train|vol-evaluate|replay-bench|bars-fetch|bars-bench|dump-bench|trades-fetch|trades-bench|news-fetch|news-bench|real-fetch|real-bench|outcomes-report|suspensions|crypto-fetch|crypto-bench|crypto-warn|crypto-norm|natsd-fetch|natsd-bench|anomaly-bench   (add --synthetic to use the fixture data)"""
import argparse
import json
from pathlib import Path

from . import evaluate as E
from . import model as M
from . import labels, synth, vol, vol_eval


def main(argv=None):
    p = argparse.ArgumentParser(prog="pumpml")
    sub = p.add_subparsers(dest="cmd", required=True)
    for name in ("train", "evaluate"):
        s = sub.add_parser(name)
        s.add_argument("--data", help="CSV of labeled windows (data/labels export)")
        s.add_argument("--synthetic", action="store_true", help="use the synthetic fixture instead of --data")
        s.add_argument("--out", default="models")
        s.add_argument("--version", default="dev")
        if name == "evaluate":
            s.add_argument("--current", help="model dir of the currently promoted model")
        else:
            s.add_argument("--episode-balanced", action="store_true", help="give each training episode equal weight")
    pr = sub.add_parser("promo-train", help="promotional-language classifier; default and --finetune need requirements-embed.txt, --tfidf needs only requirements.txt")
    pr.add_argument("--data", required=True, help="folder of PumpSense chat_data CSVs (date, text, Pump); stays local")
    pr.add_argument("--out", default="models")
    pr.add_argument("--version", default="dev")
    g = pr.add_mutually_exclusive_group()
    g.add_argument("--finetune", action="store_true", help="fine-tune the MiniLM encoder (CUDA GPU required)")
    g.add_argument("--tfidf", action="store_true", help="TF-IDF word 1-2 grams + logistic regression (no embedding model)")
    v = sub.add_parser("vol-baseline")
    v.add_argument("--bars", help="one-minute bars CSV")
    v.add_argument("--synthetic", action="store_true")
    v.add_argument("--watchlist", nargs="*")
    v.add_argument("--out", default="vol-baseline.json")
    t = sub.add_parser("vol-train")
    t.add_argument("--bars", help="one-minute bars CSV")
    t.add_argument("--synthetic", action="store_true")
    t.add_argument("--watchlist", nargs="*")
    t.add_argument("--out", default="models")
    t.add_argument("--version", default="dev")
    e = sub.add_parser("vol-evaluate")
    e.add_argument("--bars", help="one-minute bars CSV")
    e.add_argument("--synthetic", action="store_true")
    e.add_argument("--watchlist", nargs="*")
    e.add_argument("--model-dir", required=True)
    e.add_argument("--calm", nargs=2, metavar=("START", "END"), help="explicit calm dates (default: percentile rule)")
    e.add_argument("--stressed", nargs=2, metavar=("START", "END"), help="explicit stressed dates")
    rb = sub.add_parser("replay-bench", help="score the pipeline replay CSV (DetectionBenchmarkTest) with every scorer")
    rb.add_argument("--data", required=True, help="CSV written by DetectionBenchmarkTest (-Dbench.out=...)")
    rb.add_argument("--out", help="write the full report here as JSON")
    rb.add_argument("--no-learned", action="store_true", help="skip the learned models (rule tables only)")
    bf = sub.add_parser("bars-fetch", help="download minute and daily bars around each labeled episode (Yahoo, no keys)")
    bf.add_argument("--source", choices=["yahoo", "alpaca"], default="yahoo", help="yahoo needs no keys (default); alpaca uses your keys")
    bf.add_argument("--labels", help="episodes CSV (default data/labels/episodes.csv)")
    bf.add_argument("--out", help="output folder (default ml/data/bars, gitignored)")
    bf.add_argument("--class", dest="cls", action="append", help="only these label classes (repeatable)")
    bb = sub.add_parser("bars-bench", help="score recorded minute bars with the rules-v1 market terms per label class")
    bb.add_argument("--bars", help="bars CSV (default ml/data/bars/bars.csv)")
    bb.add_argument("--labels", help="episodes CSV (default data/labels/episodes.csv)")
    bb.add_argument("--out", help="write the full report here as JSON")
    db = sub.add_parser("dump-bench", help="replay the opt-in dump signal on recorded minute bars, with its on/off verdict")
    db.add_argument("--bars", help="bars CSV (default ml/data/bars/bars.csv)")
    db.add_argument("--labels", help="episodes CSV (default data/labels/episodes.csv)")
    db.add_argument("--daily", action="store_true", help="use the daily bars (data/bars/daily.csv), which cover every episode")
    db.add_argument("--out", default="data/bars/dump-report.json", help="full report as JSON (default under ml/data)")
    tf = sub.add_parser("trades-fetch", help="download Alpaca trade prints for a few days of each episode (optional: needs your Alpaca keys; no keyless source has prints)")
    tf.add_argument("--labels", help="episodes CSV (default data/labels/episodes.csv)")
    tf.add_argument("--out", help="output folder (default ml/data/trades, gitignored)")
    tf.add_argument("--class", dest="cls", action="append", help="only these label classes (repeatable)")
    tf.add_argument("--days", type=int, default=5, help="days per episode (busiest by dollar volume when bars exist)")
    tf.add_argument("--bars", help="minute bars from bars-fetch, used to pick the days (default ml/data/bars/bars.csv)")
    tb = sub.add_parser("trades-bench", help="score recorded trades with and without the opt-in buy-burst rows")
    tb.add_argument("--minutes", help="minutes CSV from trades-fetch (default ml/data/trades/minutes.csv)")
    tb.add_argument("--labels", help="episodes CSV (default data/labels/episodes.csv)")
    tb.add_argument("--out", help="write the full report here as JSON")
    nf = sub.add_parser("news-fetch", help="download news for the watchlist and bars for each news day (Yahoo, no keys)")
    nf.add_argument("--source", choices=["yahoo", "alpaca"], default="yahoo", help="yahoo needs no keys (default); alpaca uses your keys")
    nf.add_argument("--symbols", help="comma-separated symbols (default WATCHLIST from the environment)")
    nf.add_argument("--days", type=int, default=30, help="days of news to read, ending yesterday")
    nf.add_argument("--out", help="output folder (default ml/data/news, gitignored)")
    nb = sub.add_parser("news-bench", help="score real news moves with and without the opt-in stale-news setting")
    nb.add_argument("--data", help="folder from news-fetch (default ml/data/news)")
    nb.add_argument("--out", help="write the full report here as JSON")
    rf = sub.add_parser("real-fetch", help="bars-fetch, news-fetch and (with --source alpaca) trades-fetch in one step")
    rf.add_argument("--source", choices=["yahoo", "alpaca"], default="yahoo", help="yahoo needs no keys (default); alpaca uses your keys")
    rf.add_argument("--trade-days", type=int, default=5, help="trade days per episode")
    rf.add_argument("--news-days", type=int, default=30, help="days of news to read, ending yesterday")
    rf.add_argument("--symbols", help="comma-separated news symbols (default WATCHLIST from the environment)")
    orp = sub.add_parser("outcomes-report", help="the flags' live track record against ordinary stocks (your own API)")
    orp.add_argument("--api", default="http://127.0.0.1", help="your PumpWatch address (default the local proxy)")
    orp.add_argument("--days", type=int, default=90, help="flags raised in the last this many days")
    orp.add_argument("--summary", help="read a saved /api/v1/outcomes/summary response instead of calling the API")
    orp.add_argument("--bars", help="bars CSV for the ordinary-stock rates (default ml/data/bars/bars.csv)")
    orp.add_argument("--labels", help="episodes CSV (default data/labels/episodes.csv)")
    orp.add_argument("--out", default="data/outcomes-report.json")
    rx = sub.add_parser("real-bench", help="bars-, trades- and news-bench on what real-fetch saved, with one verdict each")
    rx.add_argument("--out", help="report folder (default ml/data/real-bench, gitignored)")
    su = sub.add_parser("suspensions", help="SEC trading suspensions not yet in the label set, for review")
    su.add_argument("--feed", help="RSS feed URL (default: the SEC trading suspensions feed)")
    su.add_argument("--file", help="read a saved copy of the feed instead of downloading it")
    su.add_argument("--labels", help="episodes CSV (default data/labels/episodes.csv)")
    su.add_argument("--out", default="data/suspensions-to-review.csv", help="review CSV (default under ml/data, gitignored)")
    cf = sub.add_parser("crypto-fetch", help="download the public labeled crypto pump features (MIT) into ml/data/sapienza")
    cf.add_argument("--out", help="output folder (default ml/data/sapienza, gitignored)")
    cb = sub.add_parser("crypto-bench", help="held-out real-event benchmark on the crypto pump features")
    cb.add_argument("--data", help="folder from crypto-fetch (default ml/data/sapienza)")
    cb.add_argument("--chunk", default="25S", choices=["5S", "15S", "25S"])
    cb.add_argument("--seeds", type=int, default=3, help="seeds for the learned models")
    cb.add_argument("--out", default="data/crypto-bench.json")
    sh = sub.add_parser("shadow-eval", help="compare saved pump scores without publishing alerts")
    sh.add_argument("--calibration", type=Path, required=True, help="earlier labeled windows CSV")
    sh.add_argument("--data", type=Path, required=True, help="held-out windows CSV")
    sh.add_argument("--candidate", type=Path, required=True, help="trained pump model directory")
    sh.add_argument("--false-alerts", type=float, default=0.25, help="calibration budget per negative ticker-day")
    sh.add_argument("--out", type=Path, default=Path("data/shadow"), help="local report and score export folder")
    cw = sub.add_parser("crypto-warn", help="held-out early-warning benchmark: alerts before a crypto pump starts")
    cw.add_argument("--data", help="folder from crypto-fetch (default ml/data/sapienza)")
    cw.add_argument("--chunk", default="25S", choices=["5S", "15S", "25S"])
    cw.add_argument("--out", default="data/early-warning.json")
    cn = sub.add_parser("crypto-norm", help="held-out test of the start rule scored against each coin's own last 6 hours")
    cn.add_argument("--data", help="folder from crypto-fetch (default ml/data/sapienza)")
    cn.add_argument("--chunk", default="25S", choices=["5S", "15S", "25S"])
    cn.add_argument("--out", default="data/crypto-norm.json")
    nf = sub.add_parser("natsd-fetch", help="download the organic spike set (NatSD, MIT) into ml/data/natsd")
    nf.add_argument("--out", help="output folder (default ml/data/natsd, gitignored)")
    nb = sub.add_parser("natsd-bench", help="how often each crypto scorer alerts on organic price spikes and drawdowns")
    nb.add_argument("--data", help="folder from crypto-fetch (default ml/data/sapienza)")
    nb.add_argument("--natsd", help="folder from natsd-fetch (default ml/data/natsd)")
    nb.add_argument("--chunk", default="25S", choices=["5S", "15S", "25S"])
    nb.add_argument("--out", default="data/natsd-bench.json")
    ab = sub.add_parser("anomaly-bench", help="label-free scorers (PCA error, isolation forest) on the crypto pumps and organic moves")
    ab.add_argument("--data", help="folder from crypto-fetch (default ml/data/sapienza)")
    ab.add_argument("--natsd", help="folder from natsd-fetch (default ml/data/natsd; skipped if missing)")
    ab.add_argument("--chunk", default="25S", choices=["5S", "15S", "25S"])
    ab.add_argument("--out", default="data/anomaly-bench.json")
    a = p.parse_args(argv)

    if a.cmd == "anomaly-bench":
        from . import anomaly as AN
        from . import crypto_bench as C
        AN.run(Path(a.data) if a.data else C.DEFAULT_DIR, Path(a.natsd) if a.natsd else None, a.chunk, a.out)
        return

    if a.cmd in ("natsd-fetch", "natsd-bench"):
        from . import crypto_bench as C
        from . import natsd as N
        if a.cmd == "natsd-fetch":
            print(f"saved to {N.fetch(Path(a.out) if a.out else N.DEFAULT_DIR)}")
            return
        N.run(Path(a.data) if a.data else C.DEFAULT_DIR, Path(a.natsd) if a.natsd else N.DEFAULT_DIR, a.chunk, a.out)
        return

    if a.cmd == "shadow-eval":
        from . import shadow

        try:
            result = shadow.run(a.calibration, a.data, a.candidate, a.out, a.false_alerts)
        except ValueError as error:
            p.error(str(error))
        print(json.dumps({arm: item["evaluation"] for arm, item in result["arms"].items()}, indent=2))
        return

    if a.cmd == "crypto-norm":
        from . import crypto_bench as C
        from . import crypto_norm as CN
        CN.run(Path(a.data) if a.data else C.DEFAULT_DIR, a.chunk, a.out)
        return

    if a.cmd == "crypto-warn":
        from . import crypto_bench as C
        from . import early_warning as W
        W.run(Path(a.data) if a.data else C.DEFAULT_DIR, a.chunk, a.out)
        return

    if a.cmd in ("crypto-fetch", "crypto-bench"):
        from . import crypto_bench as C
        if a.cmd == "crypto-fetch":
            print(f"saved to {C.fetch(Path(a.out) if a.out else C.DEFAULT_DIR)}")
            return
        C.run(Path(a.data) if a.data else C.DEFAULT_DIR, a.chunk, a.out, seeds=tuple(range(a.seeds)))
        return

    if a.cmd in ("real-fetch", "real-bench"):
        from . import real
        if a.cmd == "real-fetch":
            real.fetch(trade_days=a.trade_days, news_days=a.news_days, symbols=a.symbols, source=a.source)
            print("next: python -m pumpml real-bench")
            return
        r = real.bench(out_dir=Path(a.out) if a.out else real.DEFAULT_REPORT)
        print(r["markdown"])
        print(f"\nreport: {r['written_to']}")
        return

    if a.cmd == "suspensions":
        from . import suspensions as S
        xml = Path(a.file).read_bytes() if a.file else S.fetch(a.feed or S.FEED)
        rows = S.mark_known(S.parse(xml), labels.load(Path(a.labels) if a.labels else None))
        out = S.write(rows, Path(a.out))
        new = [r for r in rows if r["in_labels"] == "no"]
        print(f"{len(rows)} suspensions in the feed, {len(new)} not in the label set; review {out}")
        return

    if a.cmd == "outcomes-report":
        from . import bars, outcomes
        eps = labels.load(Path(a.labels) if a.labels else None)
        outcomes.run(a.api, a.days, Path(a.bars) if a.bars else bars.DEFAULT_OUT / "bars.csv", eps, a.out, a.summary)
        return

    if a.cmd == "dump-bench":
        from . import bars, dump
        eps = labels.load(Path(a.labels) if a.labels else None)
        default = bars.DEFAULT_OUT / ("daily.csv" if a.daily else "bars.csv")
        dump.run(Path(a.bars) if a.bars else default, eps, a.out)
        return

    if a.cmd in ("bars-fetch", "bars-bench"):
        from . import bars
        eps = labels.load(Path(a.labels) if a.labels else None)
        if a.cmd == "bars-fetch":
            eps = [e for e in eps if not a.cls or e["class"] in a.cls]
            out = Path(a.out) if a.out else bars.DEFAULT_OUT
            if a.source == "alpaca":
                cov = bars.fetch(eps, out)
            else:
                from . import yahoo
                cov = yahoo.fetch_bars(eps, out)
            got = sum(1 for c in cov if c.get("bars"))
            daily = sum(1 for c in cov if c.get("daily_bars"))
            print(f"{got} of {len(cov)} episodes returned minute bars"
                  + (f", {daily} daily bars" if a.source == "yahoo" else "") + "; details in coverage.json")
            return
        r = bars.bench(Path(a.bars) if a.bars else bars.DEFAULT_OUT / "bars.csv", eps)
        if a.out:
            Path(a.out).write_text(json.dumps(r, indent=1), encoding="utf-8")
        print(bars.markdown(r))
        return

    if a.cmd in ("trades-fetch", "trades-bench"):
        from . import trades
        eps = labels.load(Path(a.labels) if a.labels else None)
        if a.cmd == "trades-fetch":
            eps = [e for e in eps if not a.cls or e["class"] in a.cls]
            cov = trades.fetch(eps, Path(a.out) if a.out else trades.DEFAULT_OUT, days=a.days,
                               bars_csv=Path(a.bars) if a.bars else trades.DEFAULT_BARS, progress=trades.per_day_progress)
            got = sum(1 for c in cov if c["prints"])
            cut = sum(c["truncated_days"] for c in cov)
            print(f"{got} of {len(cov)} episodes returned trades ({cut} days cut at the page cap); details in coverage.json")
            return
        r = trades.bench(Path(a.minutes) if a.minutes else trades.DEFAULT_OUT / "minutes.csv", eps)
        if a.out:
            Path(a.out).write_text(json.dumps(r, indent=1, default=str), encoding="utf-8")
        print(trades.markdown(r))
        return

    if a.cmd in ("news-fetch", "news-bench"):
        import os

        from . import news
        if a.cmd == "news-fetch":
            syms = (a.symbols or os.environ.get("WATCHLIST", "")).split(",")
            out = Path(a.out) if a.out else news.DEFAULT_OUT
            if a.source == "alpaca":
                cov = news.fetch(syms, out, days=a.days)
            else:
                from . import yahoo
                cov = yahoo.fetch_news(syms, out, days=a.days)
            got = sum(1 for d in cov["days"] if d.get("bars"))
            cut = " (news cut at the page cap)" if cov["news_truncated"] else ""
            print(f"{cov['stories']} stories{cut}; bars for {got} of {len(cov['days'])} news days; details in coverage.json")
            return
        d = Path(a.data) if a.data else news.DEFAULT_OUT
        r = news.bench(d / "news.csv", d / "bars.csv")
        if a.out:
            Path(a.out).write_text(json.dumps(r, indent=1, default=str), encoding="utf-8")
        print(news.markdown(r))
        return

    if a.cmd == "replay-bench":
        from . import replay_bench
        r = replay_bench.run(a.data, Path(a.out) if a.out else None, learned=not a.no_learned)
        print(r["data"])
        print(f"rules-v1 Java/Python parity: {r['parity_rules_java_vs_python']:.3f}")
        print(replay_bench.markdown(r))
        return

    if a.cmd == "promo-train":
        from . import promo
        print(json.dumps(promo.train(Path(a.data), Path(a.out), a.version, finetune=a.finetune, tfidf=a.tfidf)["metrics"], indent=2))
        return

    if a.cmd == "vol-evaluate":
        if a.synthetic == bool(a.bars):
            p.error("give exactly one of --bars or --synthetic")
        bars = vol.synth_bars(days=30) if a.synthetic else vol.load_bars(a.bars, a.watchlist)
        r = vol_eval.evaluate(bars, Path(a.model_dir), a.calm, a.stressed)
        print(json.dumps({k: r[k] for k in ("period_rule", "gate")}, indent=2))
        return

    if a.cmd == "vol-train":
        if a.synthetic == bool(a.bars):
            p.error("give exactly one of --bars or --synthetic")
        bars = vol.synth_bars() if a.synthetic else vol.load_bars(a.bars, a.watchlist)
        print(json.dumps(vol.train(bars, Path(a.out) / f"vol-{a.version}", a.version), indent=2))
        return

    if a.cmd == "vol-baseline":
        bars = vol.synth_bars() if a.synthetic else vol.load_bars(a.bars, a.watchlist)
        print(json.dumps(vol.run(bars, a.out), indent=2))
        return
    if a.synthetic == bool(a.data):
        p.error("give exactly one of --data or --synthetic")
    df = synth.make_pump_dataset() if a.synthetic else synth.load_csv(a.data)
    if not a.synthetic:
        labels.gate_windows(df)
    note = "SYNTHETIC FIXTURE: not a real model." if a.synthetic else f"Data file: {a.data}"
    d = Path(a.out) / a.version
    if a.cmd == "train":
        info = M.train(df, d, episode_balanced=a.episode_balanced)
        print(f"trained {d}: flag level {info['flag_level']}, time-CV PR-AUC {info['cv_pr_auc']}")
    else:
        r = E.evaluate(df, d, note, Path(a.current) if a.current else None)
        print(json.dumps({k: r[k] for k in ("gate", "catalyst_violations", "flag_levels")}, indent=2))


if __name__ == "__main__":
    main()
