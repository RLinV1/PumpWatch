from datetime import date

from pumpml import holdout


def test_checked_in_holdout_is_later_than_training_and_controls_were_reviewed():
    events = holdout.read(holdout.DEFAULT_EVENTS)
    report = holdout.validate(events, holdout.labels.load())
    assert report["status_counts"] == {"documented": 9, "ambiguous": 3}
    event = events[0]
    def row(day, dollar_volume, reviewed_quiet):
        return {"ticker": event["ticker"], "day": day, "session": "regular",
                "dollar_volume": dollar_volume, "reviewed_quiet": reviewed_quiet}

    windows = [
        row(event["end"], "100", "0"),
        row("2026-11-05", "100", "0"),
        row("2026-11-06", "125", "1"),
        row("2026-11-09", "400", "1"),
    ]
    cutoff = date.fromisoformat(report["training_cutoff"])
    matched = holdout.match(events, windows, cutoff)
    assert [r["control_day"] for r in matched] == ["2026-11-06"]


def test_pair_report_excludes_missing_data_and_unreviewed_labels():
    event = holdout.read(holdout.DEFAULT_EVENTS)[0]
    windows = [dict(ticker=event["ticker"], day=day, session="regular", dollar_volume="100",
                    reviewed_quiet=str(i), review=("negative", "quiet")[i], expected_windows="1",
                    source="fixture", terms="test-only") for i, day in enumerate((event["end"], "2026-11-06"))]
    pairs = holdout.match([event], windows, date(2026, 10, 28))
    scores = [dict(ticker=r["ticker"], window_end=r["day"] + "T16:00:00Z", session="regular",
                   rules_flag="True", candidate_flag="False") for r in windows]

    def report():
        return holdout.paired_report([event], pairs, windows, scores, {event["ticker"]})

    groups = report()["groups"]
    assert groups["all"] == groups["unseen_tickers"] == groups["earnings"]
    assert groups["all"]["pairs"] == groups["all"]["event_rules_alerts"] == 1
    assert groups["all"]["control_candidate_alerts"] == 0
    windows[0]["review"] = "ambiguous"
    assert report()["groups"]["all"]["pairs"] == 0
    windows[0]["review"] = "negative"
    scores.pop()
    assert report()["excluded"]["incomplete_coverage"] == 1
