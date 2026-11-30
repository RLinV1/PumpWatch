import assert from "node:assert/strict";
import { test } from "node:test";
import { DEFAULT_MIN_SCORE, NOTIFY_KEY, SETTLE_MS, createAlertTracker, disableNotify, enableNotify, markOpen, notificationFor, notifyMessage, notifySupport, parseNotifyPrefs, readNotifyPrefs, saveNotifyPrefs, shouldNotify, showFlagNotification, subscribeNotifyPrefs } from "../lib/flag-alerts.ts";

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

function browser({ permission = "default", answer = "granted", secure = true, storageFails = false, throws = false, writeFails = false, rejects = false } = {}) {
  const store = new Map();
  const calls = { asked: 0, focus: 0, shown: [] };
  const target = new EventTarget();
  globalThis.window = { addEventListener: target.addEventListener.bind(target), removeEventListener: target.removeEventListener.bind(target), dispatchEvent: target.dispatchEvent.bind(target), focus: () => { calls.focus++; } };
  globalThis.isSecureContext = secure;
  Object.defineProperty(globalThis, "localStorage", { configurable: true, get() { if (storageFails) throw new Error("denied"); return { getItem: (k) => store.get(k) ?? null, setItem: (k, v) => { if (writeFails) throw new Error("full"); store.set(k, v); } }; } });
  globalThis.Notification = class {
    static permission = permission;
    static async requestPermission() { calls.asked++; if (rejects) throw new Error("blocked"); this.permission = answer; return answer; }
    constructor(title, options) { if (throws) throw new TypeError("Illegal constructor"); this.title = title; this.options = options; this.closed = false; calls.shown.push(this); }
    close() { this.closed = true; }
  };
  return { store, calls };
}

test("support is unsupported without the Notification API or a secure context", () => {
  browser({ permission: "granted" });
  assert.equal(notifySupport(), "granted");
  browser({ permission: "denied" });
  assert.equal(notifySupport(), "denied");
  browser({ secure: false });
  assert.equal(notifySupport(), "unsupported");
  browser();
  delete globalThis.Notification;
  assert.equal(notifySupport(), "unsupported");
});

test("turning notifications on asks for permission only once and saves the choice", async () => {
  const { store, calls } = browser();
  assert.equal(calls.asked, 0);
  assert.equal(await enableNotify(), "on");
  assert.equal(calls.asked, 1);
  assert.deepEqual(JSON.parse(store.get(NOTIFY_KEY)), { enabled: true, minScore: 65 });
  assert.equal(await enableNotify(), "on");
  assert.equal(calls.asked, 1);
  store.set(NOTIFY_KEY, '{"enabled":true,"minScore":80}');
  assert.equal(disableNotify(), "off");
  assert.deepEqual(JSON.parse(store.get(NOTIFY_KEY)), { enabled: false, minScore: 80 });
});

test("a denied or unsupported browser stays off with a clear message", async () => {
  const denied = browser({ answer: "denied" });
  assert.equal(await enableNotify(), "denied");
  assert.equal(denied.store.has(NOTIFY_KEY), false);
  const blocked = browser({ permission: "denied" });
  assert.equal(await enableNotify(), "denied");
  assert.equal(blocked.calls.asked, 0);
  const insecure = browser({ secure: false });
  assert.equal(await enableNotify(), "unsupported");
  assert.equal(insecure.calls.asked, 0);
  assert.equal(notifyMessage("denied", 65), "Notifications are not allowed for this site. Allow them in your browser's site settings, then try again.");
  assert.equal(notifyMessage("unsupported", 65), "This browser cannot show notifications here.");
  assert.equal(notifyMessage("on", 80), "Notifications on for watchlist flags scoring 80 or more.");
  assert.equal(notifyMessage("off", 65), "Notifications off.");
});

test("a notification click focuses the tab and selects the ticker; a throwing constructor is ignored", () => {
  const { calls } = browser({ permission: "granted" });
  const picked = [];
  showFlagNotification(flag(9), "mock", (t) => picked.push(t));
  assert.equal(calls.shown.length, 1);
  assert.equal(calls.shown[0].title, "MOCK GME flag: 74 Pump likely");
  assert.equal(calls.shown[0].options.tag, "pumpwatch-flag-9");
  calls.shown[0].onclick();
  assert.equal(calls.focus, 1);
  assert.deepEqual(picked, ["GME"]);
  assert.equal(calls.shown[0].closed, true);
  browser({ permission: "granted", throws: true });
  assert.doesNotThrow(() => showFlagNotification(flag(10), "mock", () => {}));
});

test("a full storage quota keeps the choice readable for this session, and a later save clears it", async () => {
  browser({ permission: "granted", writeFails: true });
  assert.equal(await enableNotify(), "session");
  assert.deepEqual(parseNotifyPrefs(readNotifyPrefs()), { enabled: true, minScore: 65 });
  const { store } = browser({ permission: "granted" });
  assert.equal(disableNotify(), "off");
  assert.equal(store.get(NOTIFY_KEY), JSON.stringify({ enabled: false, minScore: 65 }));
  assert.equal(readNotifyPrefs(), store.get(NOTIFY_KEY));
});

test("a rejected permission request reads as denied", async () => {
  browser({ rejects: true });
  assert.equal(await enableNotify(), "denied");
});

test("a throwing click handler still closes the notification", () => {
  const { calls } = browser({ permission: "granted" });
  showFlagNotification(flag(11), "mock", () => { throw new Error("boom"); });
  assert.throws(() => calls.shown[0].onclick());
  assert.equal(calls.shown[0].closed, true);
});

test("saving preferences notifies subscribers until they unsubscribe", () => {
  browser({ permission: "granted" });
  let n = 0;
  const off = subscribeNotifyPrefs(() => { n++; });
  saveNotifyPrefs({ enabled: true, minScore: 80 });
  assert.equal(n, 1);
  off();
  saveNotifyPrefs({ enabled: false, minScore: 80 });
  assert.equal(n, 1);
});

test("storage failure keeps the choice for this session only", async () => {
  browser({ storageFails: true });
  assert.equal(readNotifyPrefs(), null);
  assert.equal(await enableNotify(), "session");
  assert.deepEqual(parseNotifyPrefs(readNotifyPrefs()), { enabled: true, minScore: 65 });
  assert.equal(notifyMessage("session", 65), "Notifications on for this session only. Allow browser storage to keep the setting.");
  assert.equal(disableNotify(), "off");
  assert.equal(parseNotifyPrefs(readNotifyPrefs()).enabled, false);
});
