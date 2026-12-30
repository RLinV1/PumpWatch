from __future__ import annotations

import pytest

from portfolio_risk.data.market_data import _price_is_fresh

# 2026-11-09 is a Monday. Times are UTC; 17:00 UTC is noon Eastern.
CASES = [
    ("2026-11-09", "2026-11-12T17:00Z", False),  # Mon cache on Thu
    ("2026-11-11", "2026-11-12T17:00Z", True),   # Wed bar on Thu (previous weekday)
    ("2026-11-13", "2026-11-14T17:00Z", True),   # Fri bar on Sat
    ("2026-11-13", "2026-11-15T17:00Z", True),   # Fri bar on Sun
    ("2026-11-13", "2026-11-16T14:00Z", True),   # Fri bar on Mon before close
    ("2026-11-12", "2026-11-14T17:00Z", False),  # Thu bar on Sat
    ("2026-11-12", "2026-11-16T14:00Z", False),  # Thu bar on Mon
    ("2026-11-13", "2026-11-17T14:00Z", False),  # Fri bar on Tue
]


@pytest.mark.parametrize("last_bar,now,fresh", CASES)
def test_price_freshness(last_bar, now, fresh):
    assert _price_is_fresh(last_bar, now) is fresh


# fetched during Monday's session: the Monday bar is that morning's price, not the close
PARTIAL = [
    ("2026-11-09", "2026-11-09T19:00Z", "2026-11-09T15:00Z", True),   # Mon 14:00 NY, fetched 10:00 NY
    ("2026-11-09", "2026-11-09T21:10Z", "2026-11-09T15:00Z", True),   # Mon 16:10 NY: closing print not settled yet
    ("2026-11-09", "2026-11-10T14:00Z", "2026-11-09T15:00Z", False),  # Tue: the morning price is not Monday's close
    ("2026-11-09", "2026-11-10T14:00Z", "2026-11-09T22:00Z", True),   # fetched after Monday's close
    ("2026-11-06", "2026-11-09T14:00Z", "2026-11-07T12:00Z", True),   # Fri bar fetched on Sat
]


@pytest.mark.parametrize("last_bar,now,fetched,fresh", PARTIAL)
def test_a_bar_fetched_mid_session_is_stale_once_that_session_closed(last_bar, now, fetched, fresh):
    assert _price_is_fresh(last_bar, now, fetched_at=fetched) is fresh
