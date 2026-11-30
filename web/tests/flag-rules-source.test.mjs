import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { test } from "node:test";

const web = resolve(import.meta.dirname, "..");
const read = (p) => readFileSync(resolve(web, p), "utf8");

test("flag disclosure shows its state and names the ticker", () => {
  const src = read("components/live-view.tsx");
  const start = src.indexOf("Why this flag");
  const part = src.slice(src.lastIndexOf("<details", start), src.indexOf("</details>", start));
  assert.match(part, /<details className="group /);
  assert.match(part, /<span aria-hidden="true" className="group-open:hidden">\+<\/span>/);
  assert.match(part, /<span aria-hidden="true" className="hidden group-open:inline">−<\/span>/);
  assert.match(part, /<span className="sr-only"> for \{f\.ticker\}<\/span>/);
  assert.doesNotMatch(part, /<details[^>]*\sopen/);
});

test("8-K item rows are separated like rule rows", () => {
  const src = read("components/flag-rules.tsx");
  const row = src.split("\n").find((l) => l.includes("itemLabel(code)"));
  assert.match(row, /border-t border-line/);
});
