import assert from "node:assert/strict";
import { test } from "node:test";
import { FIRST_RETRY_MS, MAX_RETRY_MS, openFlagStream } from "../lib/stream.ts";

function harness() {
  const sources = [], timers = [];
  const create = (url) => {
    const s = { url, readyState: 0, closed: false, listeners: {}, onopen: null, onerror: null,
      close() { this.closed = true; this.readyState = 2; }, addEventListener(type, fn) { this.listeners[type] = fn; } };
    sources.push(s);
    return s;
  };
  const clock = { set: (fn, ms) => { timers.push({ fn, ms }); return timers.length; }, clear: (t) => { timers[t - 1].cleared = true; } };
  return { sources, timers, create, clock };
}

test("a stream the server refuses is opened again with a growing delay", () => {
  const h = harness();
  const events = [];
  const stop = openFlagStream("/s", { open: () => events.push("open"), error: () => events.push("error"), flag: (d) => events.push(d) }, h.create, h.clock);
  for (let i = 0; i < 7; i++) {
    const s = h.sources.at(-1);
    s.readyState = 2; // the browser closed it after an HTTP error
    s.onerror();
    h.timers.at(-1).fn();
  }
  assert.deepEqual(h.timers.map((t) => t.ms), [2000, 4000, 8000, 16000, 32000, 60000, 60000]);
  assert.equal(h.sources.length, 8);
  h.sources.at(-1).onopen();
  h.sources.at(-1).readyState = 2;
  h.sources.at(-1).onerror();
  assert.equal(h.timers.at(-1).ms, FIRST_RETRY_MS); // a stream that opened resets the delay
  h.sources.at(-1).listeners.flag({ data: "payload" });
  assert.ok(events.includes("payload"));
  stop();
  assert.ok(h.timers.at(-1).cleared && h.sources.at(-1).closed);
  assert.ok(MAX_RETRY_MS === 60000);
});

test("a dropped connection the browser is already retrying is left to the browser", () => {
  const h = harness();
  openFlagStream("/s", { open() {}, error() {}, flag() {} }, h.create, h.clock);
  h.sources[0].readyState = 0; // CONNECTING: the browser reconnects with Last-Event-ID
  h.sources[0].onerror();
  assert.equal(h.timers.length, 0);
  assert.equal(h.sources.length, 1);
});
