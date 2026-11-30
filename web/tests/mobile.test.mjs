import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

test("hover rules in the global stylesheet only apply to devices that can hover", () => {
  const css = read("app/globals.css");
  const gate = "(hover: hover) and (pointer: fine)";
  for (const match of css.matchAll(/^[^\n{}]*:hover[^\n{}]*[,{]/gm)) {
    const before = css.slice(0, match.index);
    const opened = before.lastIndexOf(gate);
    assert.ok(opened !== -1 && before.slice(opened).split("{").length - before.slice(opened).split("}").length >= 1, `ungated hover: ${match[0].trim()}`);
  }
  assert.doesNotMatch(css, /\.tape:focus-within/);
});

test("the root layout sets the black browser chrome colour", () => {
  assert.match(read("app/layout.tsx"), /export const viewport: Viewport = \{[^}]*themeColor: "#000000"/);
});

test("below lg the Ask launcher sits in the sticky header instead of over the panels", () => {
  const widget = read("components/assistant-widget.tsx");
  const launcher = widget.match(/aria-controls="assistant-window"[\s\S]*?className=\{?[`"]([^`"]+)/)[1];
  assert.match(launcher, /(^|\s)top-1(\s|$)/);
  assert.match(launcher, /lg:top-auto/);
  assert.match(launcher, /lg:bottom-1/);
  assert.doesNotMatch(launcher, /(^|\s)bottom-3(\s|$)/);
  assert.match(read("components/live-view.tsx"), /<header className="sticky top-0[^"]*"[\s\S]{0,200}max-lg:pr-24/);
});

test("touch targets reach 44px on coarse pointers", () => {
  assert.match(read("app/globals.css"), /@media \(pointer: coarse\) \{\s*\.range \{\s*height: 44px;/);
  assert.match(read("components/workspace-toolbar.tsx"), /const keyClass = "[^"]*min-w-11/);
});
