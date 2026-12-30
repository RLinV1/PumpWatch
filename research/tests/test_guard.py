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
