import assert from "node:assert/strict";
import { test } from "node:test";
import { MAX_MARKS, applyFilter, parseMarks, setMark } from "../lib/flag-marks.ts";

const flag = (id, at = "2026-01-06T15:00:00Z") => ({ id, ticker: "GME", raisedAt: at });

test("saving and reviewing are independent, and a flag with neither is forgotten", () => {
  let m = setMark([], flag(1), "saved", true);
  m = setMark(m, flag(1), "reviewed", true);
  assert.deepEqual(m, [{ ...flag(1), saved: true, reviewed: true }]);
  m = setMark(m, flag(1), "reviewed", false);
  assert.equal(m[0].saved, true);
  assert.deepEqual(setMark(m, flag(1), "saved", false), []);
});

test("saved and unreviewed filters", () => {
  let m = setMark([], flag(1), "saved", true);
  m = setMark(m, flag(1), "reviewed", true);
  m = setMark(m, flag(2), "saved", true);
  const flags = [flag(1), flag(2), flag(3)];
  assert.deepEqual(applyFilter(flags, m, "saved").map((f) => f.id), [1, 2]);
  assert.deepEqual(applyFilter(flags, m, "unreviewed").map((f) => f.id), [2, 3]);
  assert.equal(applyFilter(flags, m, "all").length, 3);
});

test("corrupt storage reads as no marks and bad entries are dropped", () => {
  assert.deepEqual(parseMarks("{not json"), []);
  assert.deepEqual(parseMarks('{"id":1}'), []);
  const raw = JSON.stringify([{ ...flag(1), saved: true, reviewed: false }, { id: -1, ticker: "x", raisedAt: "no", saved: 1 }, { ...flag(1), saved: false, reviewed: true }]);
  assert.deepEqual(parseMarks(raw), [{ ...flag(1), saved: true, reviewed: false }]);
});

test("the list is bounded and keeps saved flags over reviewed ones", () => {
  let m = setMark([], flag(1, "2026-01-01T00:00:00Z"), "saved", true);
  for (let i = 2; i <= MAX_MARKS + 5; i++) m = setMark(m, flag(i, new Date(Date.parse("2026-01-02T00:00:00Z") + i * 60e3).toISOString()), "reviewed", true);
  assert.equal(m.length, MAX_MARKS);
  assert.ok(m.some((x) => x.id === 1 && x.saved));
  assert.ok(!m.some((x) => x.id === 2));
});
