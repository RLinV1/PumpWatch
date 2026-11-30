import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { test } from "node:test";

const read = (p) => readFileSync(resolve(import.meta.dirname, "..", p), "utf8");

test("the score chart draws price in cyan with honest empty, failure and mock states", () => {
  const chart = read("components/live-chart.tsx");
  for (const s of [/Price unavailable/, /No price bars in this window/, /PRICE 5-MIN CLOSE/, /MOCK/, /var\(--cyan\)/, /strokeLinecap="square"/, /priceLine\(/, /priceStatus\(/, /Score and price timeline for/]) assert.match(chart, s);
  assert.match(chart, /top: "calc\(90% - 1\.2em\)"/);
  assert.doesNotMatch(chart, /--up|--down|text-up|text-down/);
  assert.doesNotMatch(chart, /\b(buy|sell)\b/i);
});

test("the live view feeds bars into the chart and the landing chart is unchanged", () => {
  const view = read("components/live-view.tsx");
  assert.match(view, /useApi<PriceBars>\(`\/api\/v1\/tickers\/\$\{ticker\}\/bars`, 60000, nonce, 6, refreshKey\)/);
  assert.match(view, /<LiveChart t=\{data\} tall price=\{price\} \/>/);
  assert.match(read("components/live-market.tsx"), /<LiveChart t=\{timeline\} \/>/);
});
