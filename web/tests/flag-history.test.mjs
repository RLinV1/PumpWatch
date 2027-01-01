import assert from "node:assert/strict";
import { test } from "node:test";
import { historyPath, nyMidnight } from "../lib/flag-history.ts";

test("a history day is a New York day in winter and summer", () => {
  assert.equal(nyMidnight("2026-01-06"), "2026-01-06T05:00:00.000Z");
  assert.equal(nyMidnight("2026-07-06"), "2026-07-06T04:00:00.000Z");
  assert.equal(nyMidnight("2026-01-06", 1), "2026-01-07T05:00:00.000Z");
  assert.equal(nyMidnight("2026-03-08"), "2026-03-08T05:00:00.000Z"); // the night clocks spring forward
});

test("the history query carries the filters and the last flag as the cursor", () => {
  const path = historyPath({ ticker: " gme ", from: "2026-01-05", to: "2026-01-06" }, { id: 42, raisedAt: "2026-01-06T15:00:00Z" });
  const q = new URLSearchParams(path.split("?")[1]);
  assert.equal(path.split("?")[0], "/api/v1/flags");
  assert.equal(q.get("ticker"), "GME");
  assert.equal(q.get("from"), "2026-01-05T05:00:00.000Z");
  assert.equal(q.get("to"), "2026-01-07T05:00:00.000Z");
  assert.equal(q.get("before"), "2026-01-06T15:00:00Z_42");
  assert.equal(q.get("limit"), "25");
  assert.equal(new URLSearchParams(historyPath({ ticker: "", from: "", to: "" }).split("?")[1]).has("ticker"), false);
});
