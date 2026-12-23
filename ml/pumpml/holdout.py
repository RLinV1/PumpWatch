"""Validate a frozen hard-negative cohort and match independently reviewed control sessions."""
import argparse
import csv
import json
import math
import re
from collections import Counter
from datetime import date, timedelta
from pathlib import Path

from . import labels

DEFAULT_EVENTS = Path(__file__).resolve().parents[2] / "data" / "labels" / "holdout" / "events.csv"
KINDS = {"earnings", "corporate-action", "mixed-catalyst", "retail-rally", "thin-trading"}


def read(path: Path) -> list[dict]:
    with path.open(encoding="utf-8", newline="") as source:
        return list(csv.DictReader(source))


def validate(events: list[dict], training: list[dict]) -> dict:
    cutoff = max(date.fromisoformat(row["end"]) for row in training)
    symbols = {row["ticker"] for row in training}
    by_ticker = {}
    ids = set()
    for row in events:
        ticker = row["ticker"]
        start, end = date.fromisoformat(row["start"]), date.fromisoformat(row["end"])
        if not re.fullmatch(r"[A-Z.]{1,10}", ticker) or not re.fullmatch(r"HN[0-9]{2,}", row["id"]):
            raise ValueError(f"invalid ticker or id for {row}")
        if row["id"] in ids or start <= cutoff or end < start:
            raise ValueError(f"invalid or overlapping training dates for {row['id']}")
        ids.add(row["id"])
        if any(start <= last and end >= first for first, last in by_ticker.get(ticker, [])):
            raise ValueError(f"overlapping holdout events for {ticker}")
        by_ticker.setdefault(ticker, []).append((start, end))
        links = row["source"].split()
        if (row["status"] not in {"documented", "ambiguous"} or row["kind"] not in KINDS
                or not links or not all(link.startswith("https://") for link in links)):
            raise ValueError(f"invalid source or category for {row['id']}")
    return {
        "training_cutoff": cutoff.isoformat(),
        "event_counts": dict(Counter(row["kind"] for row in events)),
        "status_counts": dict(Counter(row["status"] for row in events)),
        "unseen_tickers": sorted(by_ticker.keys() - symbols),
    }


def match(events: list[dict], windows: list[dict], cutoff: date) -> list[dict]:
    sessions = {}
    blocked = {}
    for event in events:
        blocked.setdefault(event["ticker"], []).append(
            (date.fromisoformat(event["start"]), date.fromisoformat(event["end"])))
    for row in windows:
        day = date.fromisoformat(row["day"])
        key = (row["ticker"], day, row["session"])
        volume = float(row["dollar_volume"])
        if key in sessions or not math.isfinite(volume) or volume <= 0:
            raise ValueError(f"invalid or duplicate session: {key}")
        sessions[key] = (volume, row["reviewed_quiet"] == "1")
    used = set()
    matches = []
    for event in events:
        if event["status"] != "documented":
            continue
        ticker, day = event["ticker"], date.fromisoformat(event["end"])
        for (symbol, anchor, session), (volume, _) in sessions.items():
            if (symbol, anchor) != (ticker, day):
                continue
            ranked = []
            for key, (control_volume, quiet) in sessions.items():
                other, when, segment = key
                if (not quiet or key in used or other != ticker or segment != session or when <= cutoff
                        or abs(when - day) > timedelta(days=28)
                        or any(first <= when <= last for first, last in blocked[ticker])):
                    continue
                ratio = control_volume / volume
                if 0.5 <= ratio <= 2:
                    ranked.append((abs(math.log(ratio)), abs(when - day), when, key))
            control = min(ranked) if ranked else None
            if control:
                used.add(control[-1])
            matches.append({"episode": event["id"], "ticker": ticker, "session": session,
                            "control_day": control[2].isoformat() if control else None})
    return matches


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--events", type=Path, default=DEFAULT_EVENTS)
    parser.add_argument("--training", type=Path)
    parser.add_argument("--windows", type=Path)
    args = parser.parse_args()
    try:
        events = read(args.events)
        report = validate(events, labels.load(args.training))
        if args.windows:
            report["controls"] = match(events, read(args.windows), date.fromisoformat(report["training_cutoff"]))
    except (KeyError, ValueError) as error:
        parser.error(str(error))
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
