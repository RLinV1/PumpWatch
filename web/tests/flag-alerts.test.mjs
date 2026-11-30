import assert from "node:assert/strict";
import { test } from "node:test";
import { DEFAULT_MIN_SCORE, NOTIFY_KEY, SETTLE_MS, createAlertTracker, markOpen, notificationFor, parseNotifyPrefs, shouldNotify } from "../lib/flag-alerts.ts";

const flag = (id, ticker = "GME", score = 74) => ({ id, ticker, raisedAt: "2026-01-01T00:00:00Z", evidence: { score, modelVersion: "mock-rules-v1", topContributors: [], postCount: 80, tradeCount: 200, catalyst: null } });
const on = { prefs: { enabled: true, minScore: 65 }, permission: "granted", watchlist: ["GME", "AMC"] };

test("saved notify preferences default to off at 65 and reject corrupted data", () => {
  assert.equal(NOTIFY_KEY, "pumpwatch:notify:v1");
  assert.equal(DEFAULT_MIN_SCORE, 65);
  assert.deepEqual(parseNotifyPrefs('{"enabled":true,"minScore":80}'), { enabled: true, minScore: 80 });
  for (const raw of [null, "{broken", "[]", '{"enabled":"yes","minScore":65}', '{"enabled":true,"minScore":64}', '{"enabled":true}']) {
    assert.deepEqual(parseNotifyPrefs(raw), { enabled: false, minScore: 65 }, String(raw));
  }
});

test("only streamed watchlist flags at or above the minimum score notify", () => {
  const t = createAlertTracker();
  markOpen(t, 0);
  const now = SETTLE_MS;
  assert.equal(shouldNotify(t, flag(1, "GME", 65), { ...on, now }), true);
  assert.equal(shouldNotify(t, flag(2, "GME", 64.9), { ...on, now }), false);
  assert.equal(shouldNotify(t, flag(3, "SNDL", 90), { ...on, now }), false);
  assert.equal(shouldNotify(t, flag(4), { ...on, prefs: { enabled: false, minScore: 65 }, now }), false);
  assert.equal(shouldNotify(t, flag(5, "AMC", 66), { ...on, prefs: { enabled: true, minScore: 80 }, now }), false);
  ["default", "denied", "unsupported"].forEach((permission, i) => assert.equal(shouldNotify(t, flag(10 + i), { ...on, permission, now }), false, permission));
});

test("each flag id notifies at most once, across reconnects", () => {
  const t = createAlertTracker();
  markOpen(t, 0);
  assert.equal(shouldNotify(t, flag(7), { ...on, now: SETTLE_MS }), true);
  assert.equal(shouldNotify(t, flag(7), { ...on, now: SETTLE_MS + 1 }), false);
  markOpen(t, 10000);
  assert.equal(shouldNotify(t, flag(7), { ...on, now: 10000 + SETTLE_MS }), false);
});

test("flags replayed right after the stream opens or reopens never notify", () => {
  const t = createAlertTracker();
  assert.equal(shouldNotify(t, flag(1), { ...on, now: 0 }), false);
  markOpen(t, 1000);
  assert.equal(shouldNotify(t, flag(2), { ...on, now: 1000 + SETTLE_MS - 1 }), false);
  assert.equal(shouldNotify(t, flag(2), { ...on, now: 1000 + SETTLE_MS }), false);
  assert.equal(shouldNotify(t, flag(3), { ...on, now: 1000 + SETTLE_MS }), true);
  markOpen(t, 20000);
  assert.equal(shouldNotify(t, flag(4), { ...on, now: 20500 }), false);
});

test("notification text is labelled, carries the notice and never advises", () => {
  const n = notificationFor(flag(42, "GME", 74.4), "mock");
  assert.equal(n.title, "MOCK GME flag: 74 Pump likely");
  assert.equal(n.options.tag, "pumpwatch-flag-42");
  assert.equal(n.options.body, "80 posts, 200 trades. Risk signal only. Not investment advice. Pumpwatch is a non-commercial project.");
  assert.equal(notificationFor(flag(42), "live").title, "GME flag: 74 Pump likely");
  assert.match(notificationFor(flag(42), undefined).title, /^MOCK /);
  assert.doesNotMatch(n.title + n.options.body, /\b(buy|sell)\b/i);
});
