import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

const source = readFileSync(new URL("../components/notify-toggle.tsx", import.meta.url), "utf8");

test("the min score select is 16px below lg so iOS does not zoom on focus", () => {
  assert.match(source, /<select[\s\S]*?text-base[^"]*lg:text-xs/);
});

test("the toggle reuses the house buttons and keeps its accessible name and pressed state", () => {
  assert.match(source, /btnPrimary/);
  assert.match(source, /btnGhost/);
  assert.match(source, /aria-pressed=\{on\}/);
  assert.match(source, /Notify me/);
});
