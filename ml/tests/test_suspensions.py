import pytest

from pumpml import suspensions as S

FEED = b"""<?xml version="1.0"?><rss version="2.0"><channel><title>Trading Suspensions</title>
<item><title>Example Mining Corp.</title><link>https://www.sec.gov/files/litigation/suspensions/2026/34-101234.pdf</link>
<description>Order of suspension of trading in Example Mining Corp. (ticker: EXMC) because of questions about promotional
activity.</description><pubDate>Tue, 03 Mar 2026 14:00:00 EST</pubDate></item>
<item><title>In the Matter of Kelvin Medical, Inc.</title><link>https://www.sec.gov/litigation/suspensions/34-82912.pdf</link>
<description>OTC Pink: KVMD</description><pubDate>Mon, 19 Mar 2018 10:00:00 EST</pubDate></item>
<item><title>No Ticker Holdings</title><link>https://www.sec.gov/x.pdf</link><description>no symbol here</description>
</item></channel></rss>"""


def test_parse_reads_company_ticker_release_and_date():
    rows = S.parse(FEED)
    assert rows[0] == {"date": "2026-03-03", "company": "Example Mining Corp", "ticker": "EXMC",
                       "release": "34-101234", "url": "https://www.sec.gov/files/litigation/suspensions/2026/34-101234.pdf"}
    assert rows[1]["company"] == "Kelvin Medical, Inc" and rows[1]["ticker"] == "KVMD"
    assert rows[2]["ticker"] == "" and rows[2]["date"] == ""


def test_known_cases_are_marked_by_release_or_by_ticker_and_date():
    eps = [{"ticker": "KVMD", "start": "2017-11-29", "end": "2018-03-16", "source_urls": "https://x/comp24201.pdf"}]
    rows = S.mark_known(S.parse(FEED), eps)
    assert [r["in_labels"] for r in rows] == ["no", "yes", "no"]


def test_fetch_needs_a_user_agent_and_sends_it(monkeypatch):
    monkeypatch.delenv("SEC_USER_AGENT", raising=False)
    with pytest.raises(SystemExit):
        S.fetch()
    seen = []

    class R:
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def read(self):
            return FEED

    S.fetch(user_agent="Name name@example.com", opener=lambda req, timeout: seen.append(req) or R())
    assert seen[0].get_header("User-agent") == "Name name@example.com"


def test_write_round_trips(tmp_path):
    out = S.write(S.mark_known(S.parse(FEED), []), tmp_path / "s.csv")
    assert out.read_text().splitlines()[0] == ",".join(S.FIELDS)
