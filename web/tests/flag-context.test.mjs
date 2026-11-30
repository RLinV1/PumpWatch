import assert from "node:assert/strict";
import { test } from "node:test";
import { flagContext } from "../lib/flag-context.ts";

const flag = (evidence) => ({ id: 1, ticker: "GME", raisedAt: "2026-01-01T00:00:00Z", evidence: { modelVersion: "rules-v1", ...evidence } });

test("the flag context is one short line with the score, counts, catalyst and drivers", () => {
  const text = flagContext(flag({ score: 74.4, postCount: 120, tradeCount: 45, catalyst: { found: true, items: ["a", "b"] }, topContributors: [{ featureGroup: "volume", delta: 12.34 }] }));
  assert.equal(text, "GME flag: score 74 of 100 (Pump likely). 120 posts, 45 trades. 2 possible catalyst(s) found, score discounted. No next-hour swing forecast yet. Driven by volume (+12.3).");
  assert.equal(flagContext(flag({ score: 20, postCount: 1, tradeCount: 2, catalyst: null, topContributors: [] })), "GME flag: score 20 of 100 (Low risk). 1 posts, 2 trades. catalyst check not run. No next-hour swing forecast yet.");
});

test("the flag context never exceeds the server cap or contains control characters", () => {
  const many = Array.from({ length: 100 }, (_, i) => ({ featureGroup: `group\n${i}`, delta: 1 }));
  const text = flagContext(flag({ score: 50, postCount: 1, tradeCount: 1, catalyst: null, topContributors: many }));
  assert.ok(text.length <= 600);
  assert.ok(!/[\u0000-\u001f]/.test(text));
});

const base = { score: 74, postCount: 120, tradeCount: 45, catalyst: { found: false, items: [] }, topContributors: [] };
const swing = { median: 3.2, upperBand: 9.5, regime: "EXTREME" };

test("the flag context includes the swing in lowercase regime", () => {
  assert.equal(flagContext({ ...flag(base), swing }), "GME flag: score 74 of 100 (Pump likely). 120 posts, 45 trades. no catalyst found. Next-hour swing: about 3.2%, up to 9.5% (high to low), extreme for this ticker. Size of move, not direction.");
});

test("the flag context says no forecast when the swing is null or absent", () => {
  const none = "GME flag: score 74 of 100 (Pump likely). 120 posts, 45 trades. no catalyst found. No next-hour swing forecast yet.";
  assert.equal(flagContext({ ...flag(base), swing: null }), none);
  assert.equal(flagContext(flag(base)), none);
});

test("the swing survives the 600 character cap when drivers are long", () => {
  const many = Array.from({ length: 100 }, (_, i) => ({ featureGroup: `group-${i}`, delta: 1 }));
  const text = flagContext({ ...flag({ ...base, topContributors: many }), swing });
  assert.ok(text.length <= 600);
  assert.ok(text.includes("Next-hour swing: about 3.2%, up to 9.5% (high to low), extreme for this ticker."));
});

test("the flag context lists fired rules after the swing and before the drivers", () => {
  const rules = [
    { name: "mention surge", feature: "mentionRatio", value: 12.4, threshold: 10, points: 35 },
    { name: "8-K filing", feature: "filings24h", value: 1, threshold: 1, points: -20 },
  ];
  assert.equal(flagContext(flag({ score: 15, postCount: 1, tradeCount: 2, catalyst: null, topContributors: [{ featureGroup: "volume", delta: 1 }], rules })),
    "GME flag: score 15 of 100 (Low risk). 1 posts, 2 trades. catalyst check not run. No next-hour swing forecast yet. Rules fired: mention surge +35 (mentionRatio 12.4, at least 10); 8-K filing -20 (filings24h 1, at least 1). Driven by volume (+1.0).");
  assert.equal(flagContext(flag({ score: 20, postCount: 1, tradeCount: 2, catalyst: null, topContributors: [], rules: [] })),
    "GME flag: score 20 of 100 (Low risk). 1 posts, 2 trades. catalyst check not run. No next-hour swing forecast yet.");
});

test("the swing and the rules survive the 600 character cap, the drivers are trimmed first", () => {
  const many = Array.from({ length: 100 }, (_, i) => ({ featureGroup: `group-${i}`, delta: 1 }));
  const rules = [{ name: "mention surge", feature: "mentionRatio", value: 12.4, threshold: 10, points: 35 }, { name: "price jump", feature: "return", value: 0.18, threshold: 0.15, points: 35 }];
  const text = flagContext({ ...flag({ ...base, topContributors: many, rules }), swing });
  assert.equal(text.length, 600);
  assert.ok(text.includes("Next-hour swing: about 3.2%, up to 9.5% (high to low), extreme for this ticker."));
  assert.ok(text.includes("Rules fired: mention surge +35 (mentionRatio 12.4, at least 10); price jump +35 (return 0.18, at least 0.15)."));
  assert.ok(text.includes("Driven by group-0"));
  assert.ok(!text.includes("group-99"));
});
