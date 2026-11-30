import assert from "node:assert/strict";
import { test } from "node:test";
import { ruleLine, ruleNumber, rulePoints } from "../lib/fired-rules.ts";

test("rule numbers and points read plainly", () => {
  assert.equal(ruleNumber(12.4), "12.4");
  assert.equal(ruleNumber(1000000), "1,000,000");
  assert.equal(ruleNumber(0.05), "0.05");
  assert.equal(ruleNumber(7.12345), "7.123");
  assert.equal(rulePoints(35), "+35");
  assert.equal(rulePoints(-20), "-20");
  assert.equal(rulePoints(0), "0");
  assert.equal(ruleLine({ name: "mention surge", feature: "mentionRatio", value: 12.4, threshold: 10, points: 35 }),
    "mention surge +35 (mentionRatio 12.4, at least 10)");
});
