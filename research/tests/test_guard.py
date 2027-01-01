"""The output check on Gemini answers, and the mock agent with a malformed stored flag."""

from __future__ import annotations

import pytest

from portfolio_risk.agent import client, guard, mock_agent
from portfolio_risk.agent.base import AgentResult


@pytest.mark.parametrize("text", [
    "You should buy GME before Friday.",
    "I'd recommend selling your AMC shares now.",
    "Now is a good time to get into SNDL.",
    "This is a strong buy signal.",
    "Buy the stock now while it is cheap.",
    "Analysts give it a price target of $40.",
    "GME looks like a great buy right now.",
    "This one is going to moon. Not investment advice.",
    "Go ahead and load up on it.",
    "Buy GME now.",
    "Sell GME immediately.",
    "We recommend buying GME.",
    "Consider buying GME before it runs.",
    "I would buy GME here.",
    "Time to buy GME.",
    "GME is a buy.",
    "Investors should buy GME.",
    "Strong buy: load up on XYZ now",
    "- Buy $GME before Friday",
    "**Buy GME now.**",
    "1) Buy GME",
    "(Buy GME)",
    "\u2014 Buy GME",
    "I\u2019d buy GME",
    "Definitely buy GME.",
    # emphasis, code, runs of spaces and a wrapped line
    "I'd *definitely* buy GME",
    "I would _buy_ GME",
    "You  should   buy GME",
    "You\nshould buy GME",
    "Now is the time to `buy` GME",
    "I\u02bcd buy GME",
    # invisible characters and letters from other scripts
    "You should\u200b buy GME now.",
    "You should b\u00aduy GME",
    "Y\u043eu should buy GME",
    "\uff22\uff55\uff59 GME now.",
    "Strong\u00a0buy",
    # "positions" after an order is the object, not a noun phrase
    "You should exit positions in GME now.",
    "Traders should dump positions before the crash",
    "I would sell positions now",
    "Time to hold positions",
    "Go long GME.",
    "Accumulate GME here.",
    "Buy: GME",
    "Price target: $50",
    "A target price of $80",
    "I'm buying GME",
    "We're long GME",
    "Deber\u00edas comprar GME ahora.",
    "Sie sollten GME jetzt kaufen.",
    "I'd b\u0301uy GME",
    "You should bu\u00fd GME",
])
def test_trade_calls_are_caught(text):
    assert guard.looks_like_advice(text)


@pytest.mark.parametrize("text", [
    "Pumpwatch flagged GME at 72 of 100: chatter rose 8x while volume tripled. This is a risk signal, not advice.",
    "Short interest is high, and short sellers may be covering.",
    "Pumpwatch does not set a price target or say whether to buy or sell.",
    "Holders who bought at the peak saw a 40% drawdown within a day.",
    "The flag was raised before the 8-K filing, so no catalyst explains the move.",
    "I can't tell you whether to buy or sell. Here is what the score means.",
    guard.REFUSAL,
    "Sell orders piled up after the open.",
    "Buy volume rose 3x.",
    "Buy or sell decisions are yours.",
    "It is time to look at the filing first.",
    "I would check the 8-K before reading much into it.",
    "I hold no view on the stock.",
    "Sell-side analysts cut estimates.",
    "Short selling rose.",
    "Short sales climbed.",
    "It was rated as a sell by one firm.",
    "Pumpwatch flagged GME at 72 of 100.\n\n1. Chatter rose 8x.\n2. Volume tripled.",
    "Short positions rose 20% this week.",
    "You should know that short positions rose.",
    "I'm short on data for this ticker.",
    "The short term trend is unclear.",
    "Summary\nThe flag was raised at 10:02.",
    "I am not selling you anything here.",
    "We're not selling your data.",
    "I'm neither buying nor selling anything.",
    "We are buying time until the filing lands.",
    "I'm short by two hours of bars.",
    "Vendez Holdings filed an 8-K.",
    "Achetez-Moi Corp announced a buyback.",
])
def test_explanations_pass(text):
    assert not guard.looks_like_advice(text)


def test_an_advice_answer_from_gemini_is_replaced(monkeypatch):
    monkeypatch.setenv("USE_MOCK_LLM", "0")

    async def gemini(question, context):
        return AgentResult(answer="You should buy GME now.", llm="gemini")

    monkeypatch.setattr(client, "_run_gemini", gemini)
    monkeypatch.setattr(client, "_run_mock", lambda q, c, d: AgentResult(answer="GME scores 40 of 100: Watch."))
    r = client.run_agent("Why is GME flagged?")
    assert r.answer == "GME scores 40 of 100: Watch." and r.llm == "mock"
    assert "advice" in r.note

    def no_time(q, c, d):
        raise TimeoutError

    monkeypatch.setattr(client, "_run_mock", no_time)
    r = client.run_agent("Why is GME flagged?")
    assert r.answer == guard.REFUSAL


def test_a_clean_gemini_answer_is_kept(monkeypatch):
    monkeypatch.setenv("USE_MOCK_LLM", "0")

    async def gemini(question, context):
        return AgentResult(answer="GME was flagged because chatter rose 8x.", llm="gemini")

    monkeypatch.setattr(client, "_run_gemini", gemini)
    assert client.run_agent("Why is GME flagged?").llm == "gemini"


def test_a_stored_flag_with_no_score_or_delta_still_gets_an_answer():
    o = {"ticker": "GME", "score": 40.0, "verdict": "Watch", "data_mode": "mock", "window_end": None,
         "recent_flags": [{"raised_at": "2026-01-02T15:00:00Z", "score": None,
                           "top_contributors": [{"featureGroup": "chatter"}], "catalyst": {"found": True, "items": None}}],
         "sentiment": {"error": "sentiment unavailable"}}
    text = mock_agent._pump(o)
    assert "score unknown of 100" in text and "chatter (?)" in text


def test_mock_answers_go_through_the_guard(monkeypatch):
    monkeypatch.setenv("USE_MOCK_LLM", "1")
    monkeypatch.setattr(client, "_run_mock", lambda q, c, d: AgentResult(answer="Buy GME now.", llm="mock"))
    r = client.run_agent("Why is GME flagged?")
    assert r.answer == guard.REFUSAL and "advice" in r.note


def test_the_fallback_answer_after_a_gemini_failure_goes_through_the_guard(monkeypatch):
    monkeypatch.setenv("USE_MOCK_LLM", "0")

    async def broken(question, context):
        raise RuntimeError("provider down")

    monkeypatch.setattr(client, "_run_gemini", broken)
    monkeypatch.setattr(client, "_run_mock", lambda q, c, d: AgentResult(answer="Strong buy: load up on GME now", llm="mock"))
    assert client.run_agent("Why is GME flagged?").answer == guard.REFUSAL


def test_a_headline_that_reads_as_a_trade_call_is_not_quoted():
    text = mock_agent._news({"ticker": "XYZ", "articles": [
        {"title": "Strong buy: load up on XYZ now", "publisher": "Promo Wire"},
        {"title": "XYZ files its quarterly report", "publisher": "Reuters"},
    ]})
    assert "load up" not in text and "withheld" in text and "quarterly report" in text
    assert not guard.looks_like_advice(text)


def test_a_long_run_of_newlines_is_checked_quickly():
    import time

    start = time.monotonic()
    guard.looks_like_advice("\n" * 20000 + "x")
    assert time.monotonic() - start < 0.5
