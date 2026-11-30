import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { test } from "node:test";

const web = resolve(import.meta.dirname, "..");
const read = (p) => readFileSync(resolve(web, p), "utf8");
const block = (src, head) => {
  const start = src.indexOf(head);
  if (start < 0) return "";
  const end = src.slice(start + head.length).search(/\n(?:export )?function /);
  return src.slice(start, end < 0 ? undefined : start + head.length + end);
};

test("the shared Swing component carries the forecast copy and no direction cue", () => {
  const swing = block(read("components/term-panel.tsx"), "export function Swing(");
  assert.ok(swing, "Swing is exported from term-panel.tsx");
  for (const copy of ["Expected range next hour: ", "swingRange(", "for this ticker.", "No forecast yet.", "Mock forecast, not a model output.", "Size of move, not direction.", "Not investment advice."]) {
    assert.ok(swing.includes(copy), copy);
  }
  assert.doesNotMatch(swing, /text-up|text-down|dirTone|signed\(|[↑↓▲▼]|\b(?:buy|sell|bullish|bearish)\b/i);
});

test("the landing evidence panel renders the shared Swing component", () => {
  const src = read("components/live-market.tsx");
  assert.match(src, /<Swing swing=\{score\?\.swing\} mock=\{data\.mode === "mock"\}/);
  assert.doesNotMatch(src, /Expected range next hour/);
});

test("the terminal chart header shows the selected ticker's own swing", () => {
  const src = read("components/live-view.tsx");
  assert.match(block(src, "function ChartPanel("), /<Swing swing=\{swing\} mock=\{mode === "mock"\}/);
  assert.match(src, /const row = scores\?\.find\(\(s\) => s\.ticker === ticker\);/);
  assert.match(src, /<ChartPanel [^>]*swing=\{row\?\.swing\}/);
});

test("each terminal flag row shows that flag's own swing and the note appears once", () => {
  const feed = block(read("components/live-view.tsx"), "function FlagFeed(");
  assert.match(feed, /<Swing swing=\{f\.swing\} mock=\{mode === "mock"\} note=\{false\}/);
  assert.equal(feed.split("Size of move, not direction. Not investment advice.").length - 1, 1);
});

test("the flags note sits above the list, outside any list item", () => {
  const feed = block(read("components/live-view.tsx"), "function FlagFeed(");
  const note = "Size of move, not direction. Not investment advice.";
  const at = feed.indexOf(note);
  assert.ok(at >= 0);
  assert.ok(at < feed.indexOf("<ul"), "note comes before the <ul");
  assert.match(feed.slice(feed.lastIndexOf("<", at - 1)), /^<p /);
});

test("the swing label is amber, the range stays white, and lines are capped", () => {
  const swing = block(read("components/term-panel.tsx"), "export function Swing(");
  assert.match(swing, /<span className="text-accent">Expected range next hour: <\/span>/);
  assert.match(swing, /<span className="text-white">\{swingRange\(swing\)\}\.<\/span>/);
  assert.match(swing, /max-w-\[62ch\]/);
});

test("the chart keeps a readable plot height under the swing line", () => {
  const chart = block(read("components/live-view.tsx"), "function ChartPanel(");
  assert.match(chart, /min-h-32 flex-1/);
});
