import type { DataMode, PriceBar, PriceBars } from "./api.ts";

export type PriceState = { data?: PriceBars; mode?: DataMode; failed: boolean; done: boolean };

const STEP_MS = 300000;

export function priceLine(bars: PriceBar[], from: number, to: number): { segments: string[]; low: number; high: number } | null {
  const inside = bars
    .map((bar) => ({ t: Date.parse(bar.at), close: bar.close }))
    .filter((bar) => bar.t >= from && bar.t <= to);
  if (inside.length === 0) return null;
  const low = Math.min(...inside.map((bar) => bar.close));
  const high = Math.max(...inside.map((bar) => bar.close));
  const x = (t: number) => (((t - from) / (to - from)) * 100).toFixed(2);
  const y = (close: number) => (high === low ? 50 : 10 + (80 * (high - close)) / (high - low)).toFixed(2);
  const runs: { t: number; close: number }[][] = [];
  for (const bar of inside) {
    const run = runs[runs.length - 1];
    if (run && bar.t - run[run.length - 1].t <= STEP_MS) run.push(bar);
    else runs.push([bar]);
  }
  const segments = runs.map((run) => {
    const points = run.map((bar) => `${x(bar.t)},${y(bar.close)}`);
    if (run.length === 1) points.push(`${x(Math.min(run[0].t + STEP_MS, to))},${y(run[0].close)}`);
    return points.join(" ");
  });
  return { segments, low, high };
}

export function priceStatus(price: PriceState, from: number, to: number): "loading" | "unavailable" | "empty" | "ready" {
  if (!price.done) return "loading";
  if (price.failed) return "unavailable";
  if (!price.data || priceLine(price.data.bars, from, to) === null) return "empty";
  return "ready";
}
