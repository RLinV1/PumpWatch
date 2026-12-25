import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

const view = readFileSync(new URL("../components/live-view.tsx", import.meta.url), "utf8");
const hook = readFileSync(new URL("../lib/use-api.ts", import.meta.url), "utf8");

test("panels the workspace hides do not poll, and fetch again when shown", () => {
  // every panel slot is wrapped with its own shown flag, the same test that hides it
  assert.match(view, /hidden=\{!workspace\.panels\.includes\(id\)\}[\s\S]{0,80}<PanelShown\.Provider value=\{workspace\.panels\.includes\(id\)\}>/);
  // the hook stops while hidden and its effect reruns (and fetches) when the flag turns back on
  assert.match(hook, /if \(!path \|\| !shown\) return;/);
  assert.match(hook, /\[path, ms, nonce, windowH, shown\]/);
});
