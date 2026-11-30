import assert from "node:assert/strict";
import { test } from "node:test";
import { priceLine, priceStatus } from "../lib/price-line.ts";

const FROM = Date.parse("2026-10-29T14:00:00Z");
const TO = FROM + 21600000;
const M = 300000;
const b = (ms, close) => ({ at: new Date(ms).toISOString(), close });

test("maps closes onto their own scale between 10 and 90", () => {
  assert.deepEqual(priceLine([b(FROM, 10), b(FROM + M, 20)], FROM, TO), { segments: ["0.00,90.00 1.39,10.00"], low: 10, high: 20 });
});

test("splits at gaps longer than five minutes and widens a lone bar to its five minutes", () => {
  assert.deepEqual(priceLine([b(FROM, 10), b(FROM + M, 20), b(FROM + 12 * M, 15)], FROM, TO).segments, ["0.00,90.00 1.39,10.00", "16.67,50.00 18.06,50.00"]);
});

test("a flat series sits mid-height", () => {
  assert.deepEqual(priceLine([b(FROM + 12 * M, 5)], FROM, TO), { segments: ["16.67,50.00 18.06,50.00"], low: 5, high: 5 });
});

test("sub-dollar closes still span the scale", () => {
  assert.deepEqual(priceLine([b(FROM, 0.0012), b(FROM + M, 0.0013)], FROM, TO).segments, ["0.00,90.00 1.39,10.00"]);
});

test("a lone bar at the right edge is clipped to the window", () => {
  assert.deepEqual(priceLine([b(TO, 5)], FROM, TO).segments, ["100.00,50.00 100.00,50.00"]);
});

test("drops bars outside the window and returns null when none remain", () => {
  assert.equal(priceLine([], FROM, TO), null);
  assert.equal(priceLine([b(FROM - M, 5), b(TO + M, 5)], FROM, TO), null);
  assert.deepEqual(priceLine([b(FROM - M, 99), b(FROM, 5)], FROM, TO), { segments: ["0.00,50.00 1.39,50.00"], low: 5, high: 5 });
});

test("priceStatus reports unavailable whenever the latest read failed", () => {
  const data = { ticker: "GME", from: new Date(FROM).toISOString(), to: new Date(TO).toISOString(), timeframe: "5Min", feed: "mock", bars: [b(FROM, 5)] };
  assert.equal(priceStatus({ done: false, failed: false }, FROM, TO), "loading");
  assert.equal(priceStatus({ done: true, failed: true }, FROM, TO), "unavailable");
  assert.equal(priceStatus({ done: true, failed: true, data }, FROM, TO), "unavailable");
  assert.equal(priceStatus({ done: true, failed: false, data: { ...data, bars: [] } }, FROM, TO), "empty");
  assert.equal(priceStatus({ done: true, failed: false, data }, FROM, TO), "ready");
});
