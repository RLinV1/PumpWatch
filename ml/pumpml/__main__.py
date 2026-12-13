"""python -m pumpml train|evaluate|vol-baseline|vol-train|vol-evaluate|replay-bench   (add --synthetic to use the fixture data)"""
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
    a = p.parse_args(argv)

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
        info = M.train(df, d)
        print(f"trained {d}: flag level {info['flag_level']}, time-CV PR-AUC {info['cv_pr_auc']}")
    else:
        r = E.evaluate(df, d, note, Path(a.current) if a.current else None)
        print(json.dumps({k: r[k] for k in ("gate", "catalyst_violations", "flag_levels")}, indent=2))


if __name__ == "__main__":
    main()
