import assert from "node:assert/strict";
import { test } from "node:test";
import { EPISODES, EPISODE_MINUTES, advance, clampMinute, play, visibleAt } from "../lib/replay-demo.ts";

const [pump, news] = EPISODES;

test("seeking back hides what had not happened yet", () => {
  assert.equal(visibleAt(pump, 40).timeline.flags.length, 1);
  const before = visibleAt(pump, pump.flagMinute - 1);
  assert.equal(before.timeline.flags.length, 0);
  assert.equal(before.flagged, false);
  assert.ok(before.events.every((e) => e.minute < pump.flagMinute));
  assert.equal(before.timeline.scores.length, pump.flagMinute);
});

test("events come in time order and the chart keeps the whole episode's axis", () => {
  const v = visibleAt(pump, EPISODE_MINUTES);
  assert.deepEqual(v.events.map((e) => e.minute), [...v.events.map((e) => e.minute)].sort((a, b) => a - b));
  assert.equal(visibleAt(pump, 3).timeline.to, v.timeline.to);
  assert.equal(v.timeline.scores.length, EPISODE_MINUTES + 1);
});

test("seek bounds", () => {
  assert.equal(clampMinute(-5), 0);
  assert.equal(clampMinute(999), EPISODE_MINUTES);
  assert.equal(clampMinute(Number.NaN), 0);
  assert.equal(visibleAt(pump, -1).timeline.scores.length, 1);
});

test("paused holds, playing advances and stops at the end", () => {
  assert.deepEqual(advance({ minute: 10, playing: false }), { minute: 10, playing: false });
  assert.deepEqual(advance({ minute: 10, playing: true }), { minute: 11, playing: true });
  assert.deepEqual(advance({ minute: EPISODE_MINUTES - 1, playing: true }), { minute: EPISODE_MINUTES, playing: false });
  assert.deepEqual(advance({ minute: EPISODE_MINUTES, playing: true }), { minute: EPISODE_MINUTES, playing: false });
  assert.deepEqual(play({ minute: EPISODE_MINUTES, playing: false }), { minute: 0, playing: true });
});

test("the two episodes end differently: one flag, one held under the line by its catalyst", () => {
  assert.ok(pump.scores.some((s) => s >= 65) && pump.scores[pump.flagMinute] >= 65);
  assert.equal(news.flagMinute, null);
  assert.ok(news.scores.every((s) => s < 65));
  assert.ok(news.events.some((e) => e.kind === "catalyst"));
});

test("the demo reads nothing from the network and never touches operator endpoints", async () => {
  const { readFile } = await import("node:fs/promises");
  for (const f of ["../lib/replay-demo.ts", "../components/replay-demo.tsx", "../app/live/replay/page.tsx"]) {
    const src = await readFile(new URL(f, import.meta.url), "utf8");
    assert.doesNotMatch(src, /fetch\(|useApi|EventSource|\/api\/v1|replay\/runs|admin/, f);
  }
});
