"""SEC trading suspensions as candidate pump labels.

The SEC suspends trading in a stock when it doubts the public information about it, often during a promotion. Most
pump episodes in data/labels/ come from suspension orders, found by hand. `python -m pumpml suspensions` reads the
SEC's trading-suspensions RSS feed and writes the orders that are not yet in episodes.csv to a review file, so new
cases reach the label set faster. A suspension is not a finding of fraud, so every row still needs a person's review
before it becomes a label (data/labels/README.md).

The SEC asks automated clients to send a User-Agent with a contact (SEC_USER_AGENT, as for the filings connector),
and to stay under 10 requests a second; this makes one request. The feed address is a setting because it could not be
checked from the build machine (sec.gov is not reachable there): confirm it opens in a browser first.
"""
import csv
import os
import re
import urllib.request
import xml.etree.ElementTree as ET
from email.utils import parsedate_to_datetime
from pathlib import Path

FEED = "https://www.sec.gov/rss/litigation/suspensions.xml"  # unverified from the build machine; see module docstring
FIELDS = ["date", "company", "ticker", "release", "url", "in_labels"]
# "(ticker: ABCD)", "(OTC: ABCD)", "Ticker Symbol ABCD", "symbol: ABCD"
# the keyword in any case ("Ticker Symbol ABCD"), the symbol itself upper case only
TICKER = re.compile(r"(?:(?i:ticker(?:\s+symbol)?|symbol)|OTC(?:\s*(?:Pink|Markets|QB))?)\s*[:\-]?\s*\(?([A-Z]{1,5})\b")
RELEASE = re.compile(r"\b34-\d{5,6}\b")


def fetch(url=FEED, user_agent=None, opener=urllib.request.urlopen) -> bytes:
    ua = user_agent or os.environ.get("SEC_USER_AGENT")
    if not ua:
        raise SystemExit("set SEC_USER_AGENT (name and contact email, as the SEC asks) before fetching")
    req = urllib.request.Request(url, headers={"User-Agent": ua, "Accept": "application/rss+xml, application/xml"})
    with opener(req, timeout=60) as r:
        return r.read()


def parse(xml: bytes) -> list[dict]:
    """One row per feed item: date, company (from the title), ticker when the text names one, release number, link."""
    rows = []
    for item in ET.fromstring(xml).iter("item"):
        title = (item.findtext("title") or "").strip()
        text = " ".join([title, item.findtext("description") or ""])
        link = (item.findtext("link") or "").strip()
        when = item.findtext("pubDate")
        try:
            date = parsedate_to_datetime(when).date().isoformat() if when else ""
        except (TypeError, ValueError):
            date = ""
        ticker = TICKER.search(text)
        release = RELEASE.search(text + " " + link)
        company = re.sub(r"^(In the Matter of|Order of Suspension of Trading( in)?)\s*", "", title, flags=re.I).strip(" .,")
        rows.append({"date": date, "company": company, "ticker": ticker.group(1) if ticker else "",
                     "release": release.group(0) if release else "", "url": link})
    return rows


def mark_known(rows: list[dict], episodes: list[dict]) -> list[dict]:
    """in_labels is yes when an episode already cites the release or the ticker with a date inside its window."""
    cited = " ".join(e.get("source_urls", "") for e in episodes)
    for r in rows:
        known = bool(r["release"]) and r["release"] in cited
        if not known and r["ticker"] and r["date"]:
            known = any(e["ticker"] == r["ticker"] and e["start"] <= r["date"] <= _plus_days(e["end"], 7) for e in episodes)
        r["in_labels"] = "yes" if known else "no"
    return rows


def _plus_days(day: str, n: int) -> str:
    import datetime as dt
    try:
        return (dt.date.fromisoformat(day) + dt.timedelta(days=n)).isoformat()
    except ValueError:
        return day


def write(rows: list[dict], out: Path) -> Path:
    out.parent.mkdir(parents=True, exist_ok=True)
    with open(out, "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=FIELDS)
        w.writeheader()
        w.writerows(rows)
    return out
