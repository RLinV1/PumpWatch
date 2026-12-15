"""The Python rules baseline must equal the Java RuleScorer table, or the evaluation compares against the wrong thing."""
import re
from pathlib import Path

from pumpml.features import BURST_RULES, RULES

JAVA = Path(__file__).resolve().parents[2] / "pipeline/src/main/java/dev/pumpwatch/pipeline/scorer/RuleScorer.java"
TERM = re.compile(r'new Term\("[^"]+", "[^"]+", "([^"]+)", ([\d_.]+), (-?\d+)\)')
MARKET = ("return", "volume", "volumeRatio")


def _java_rows():
    return {(f, float(t.replace("_", "")), float(p)) for f, t, p in TERM.findall(JAVA.read_text())
            if not f.startswith("z.")}


def test_rules_equal_rule_scorer_table():
    # rows on a longer market view (return30, volume60, ...) are checked below, not part of the window's own table
    rows = {r for r in _java_rows() if not re.search(r"\d+$", r[0])}
    assert rows == {(f, float(t), float(p)) for f, t, p in RULES + BURST_RULES}


def test_long_view_rows_repeat_the_market_rows():
    market = {(f, float(t), float(p)) for f, t, p in RULES if f in MARKET}
    for f, t, p in (r for r in _java_rows() if re.search(r"\d+$", r[0])):
        assert (re.sub(r"\d+$", "", f), t, p) in market
