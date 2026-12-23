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
