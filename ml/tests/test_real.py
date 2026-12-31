import json

import pytest

from pumpml import bars, dump, news, real, trades


def by_class(pump_new, control_new, hype_new, control_before, control_after):
    def c(new, before=0.0, after=0.0):
        return {"episodes": 3, "days": 9, "flagged": 1, "flagged_bursts": 1 + new, "newly_flagged": new,
                "flag_windows_per_day": before, "flag_windows_per_day_bursts": after,
                "burst_windows_per_day": 0.0, "median_bursts_per_window": 0.0, "median_max_burst_ratio": 1.0}
    return {"by_class": {"pump": c(pump_new), "control": c(control_new, control_before, control_after),
                         "hype_no_manipulation": c(hype_new)}}


def test_buy_bursts_turn_on_only_when_pumps_gain_twice_the_false_alarms_and_controls_stay_quiet():
    assert trades.decision(by_class(4, 1, 1, 0.20, 0.25)).startswith("turn on")
    assert trades.decision(by_class(3, 1, 1, 0.20, 0.25)).startswith("keep off")  # 3 < 2 * 2
    assert trades.decision(by_class(4, 1, 1, 0.20, 0.30)).startswith("keep off")  # control rise 0.1
    assert trades.decision(by_class(0, 0, 0, 0.0, 0.0)).startswith("keep off")  # nothing gained
    assert trades.decision({"by_class": {}}).startswith("undecided")
    assert trades.decision({"by_class": {"pump": by_class(1, 0, 0, 0, 0)["by_class"]["pump"]}}).startswith("undecided")


def test_bench_with_nothing_fetched_says_what_to_run(tmp_path):
    r = real.bench(tmp_path / "b", tmp_path / "t", tmp_path / "n", tmp_path / "out", episodes=[])
    assert r["verdicts"]["pipeline.buy-bursts"].startswith("not measured")
    assert r["verdicts"]["pipeline.stale-news"].startswith("not measured")
    assert r["verdicts"]["PIPELINE_SIGNALS_DUMP_ENABLED"].startswith("not measured")
    assert (tmp_path / "out" / "report.md").read_text(encoding="utf-8").startswith("# Real-data benchmark")


def test_bench_collects_each_check_and_its_verdict(tmp_path, monkeypatch):
    for d, f in (("b", "bars.csv"), ("t", "minutes.csv"), ("n", "news.csv"), ("n", "bars.csv")):
        (tmp_path / d).mkdir(exist_ok=True)
        (tmp_path / d / f).write_text("x\n", encoding="utf-8")
    monkeypatch.setattr(bars, "bench", lambda p, eps: {"by_class": {"pump": {"episodes_with_bars": 5, "flagged": 3}},
                                                   "opening_hour": {"decision": "half-hour opening flags 3: keep"}})
    monkeypatch.setattr(bars, "markdown", lambda r: "bars table")
    monkeypatch.setattr(dump, "bench", lambda p, eps: {"decision": "keep off: fires on 0 of 5 pump episodes"})
    monkeypatch.setattr(dump, "markdown", lambda r: "dump table")
    monkeypatch.setattr(trades, "bench", lambda p, eps: {"decision": "keep off: 0 new pump flags"})
    monkeypatch.setattr(trades, "markdown", lambda r: "trades table")
    monkeypatch.setattr(news, "bench", lambda n, b: {"decision": "turn on: stale news adds flags on 2.0%"})
    monkeypatch.setattr(news, "markdown", lambda r: "news table")
    r = real.bench(tmp_path / "b", tmp_path / "t", tmp_path / "n", tmp_path / "out", episodes=[])
    assert r["verdicts"] == {"pipeline.buy-bursts": "keep off: 0 new pump flags",
                             "pipeline.stale-news": "turn on: stale news adds flags on 2.0%",
                             "PIPELINE_SIGNALS_DUMP_ENABLED": "keep off: fires on 0 of 5 pump episodes",
                             "market rules": "pump 3 of 5 flagged",
                             "opening hour baseline (#202)": "half-hour opening flags 3: keep"}
    md = (tmp_path / "out" / "report.md").read_text(encoding="utf-8")
    assert md.index("pipeline.buy-bursts") < md.index("bars table") < md.index("dump table") < md.index("trades table") < md.index("news table")
    assert json.loads((tmp_path / "out" / "report.json").read_text(encoding="utf-8"))["verdicts"] == r["verdicts"]


def test_the_alpaca_path_needs_keys_before_anything_runs(monkeypatch, tmp_path):
    monkeypatch.delenv("ALPACA_KEY_ID", raising=False)
    monkeypatch.delenv("ALPACA_SECRET_KEY", raising=False)
    with pytest.raises(SystemExit, match="ALPACA_KEY_ID"):
        real.fetch(bars_dir=tmp_path, trades_dir=tmp_path, news_dir=tmp_path, source="alpaca")


def test_the_default_fetch_needs_no_keys_and_skips_trades(monkeypatch, tmp_path):
    from pumpml import yahoo
    monkeypatch.delenv("ALPACA_KEY_ID", raising=False)
    monkeypatch.delenv("ALPACA_SECRET_KEY", raising=False)
    monkeypatch.setenv("WATCHLIST", "GME")
    for name in ("fetch",):
        monkeypatch.setattr(bars, name, lambda *a, **k: (_ for _ in ()).throw(AssertionError("alpaca bars called")))
        monkeypatch.setattr(trades, name, lambda *a, **k: (_ for _ in ()).throw(AssertionError("alpaca trades called")))
        monkeypatch.setattr(news, name, lambda *a, **k: (_ for _ in ()).throw(AssertionError("alpaca news called")))
    monkeypatch.setattr(yahoo, "fetch_bars", lambda *a, **k: [{"bars": 0, "daily_bars": 30}, {"bars": 5, "daily_bars": 9}])
    monkeypatch.setattr(yahoo, "fetch_news", lambda *a, **k: {"stories": 2, "days": [{"bars": 390}]})
    done = real.fetch(bars_dir=tmp_path, trades_dir=tmp_path, news_dir=tmp_path, log=lambda m: None)
    assert done["bars"] == "1 of 2 episodes returned minute bars, 2 daily bars"
    assert done["trades"].startswith("skipped: no free keyless source")
    assert done["news"] == "2 stories, bars for 1 news days"


def test_a_failed_step_is_reported_and_the_next_one_still_runs(monkeypatch, tmp_path):
    monkeypatch.setenv("ALPACA_KEY_ID", "k")
    monkeypatch.setenv("ALPACA_SECRET_KEY", "s")
    monkeypatch.setenv("WATCHLIST", "GME")

    def boom(*a, **k):
        raise OSError("network down")
    monkeypatch.setattr(bars, "fetch", boom)
    monkeypatch.setattr(trades, "fetch", lambda *a, **k: [{"prints": 10}])
    monkeypatch.setattr(news, "fetch", lambda *a, **k: {"stories": 4, "days": [{"bars": 1}]})
    lines = []
    done = real.fetch(bars_dir=tmp_path, trades_dir=tmp_path, news_dir=tmp_path, log=lines.append, source="alpaca")
    assert done == {"bars": "failed: OSError", "trades": "1 of 1 episodes returned trades",
                    "news": "4 stories, bars for 1 news days"}
    assert all("k" != line and "s" != line for line in lines)
