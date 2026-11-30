import assert from "node:assert/strict";
import { test } from "node:test";
import { swingRange } from "../lib/swing.ts";

test("swingRange gives median and upper band to one decimal with no sign", () => {
  assert.equal(swingRange({ median: 3.2, upperBand: 9.5, regime: "extreme" }), "about 3.2%, up to 9.5% (high to low)");
  assert.equal(swingRange({ median: 0.6, upperBand: 12, regime: "calm" }), "about 0.6%, up to 12.0% (high to low)");
  assert.equal(swingRange({ median: 0, upperBand: 0, regime: "calm" }), "about 0.0%, up to 0.0% (high to low)");
});
