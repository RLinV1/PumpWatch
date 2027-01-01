import type { Flag } from "./api";

export const PAGE = 25;
export const TICKER = /^[A-Z.]{1,10}$/;

export type Query = { ticker: string; from: string; to: string };

/** Query string for one page: a date-only field is a New York day, as every time on the dashboard is ET. */
export function historyPath(q: Query, before?: Flag) {
  const p = new URLSearchParams({ limit: String(PAGE) });
  const ticker = q.ticker.trim().toUpperCase();
  if (ticker) p.set("ticker", ticker);
  if (q.from) p.set("from", nyMidnight(q.from));
  if (q.to) p.set("to", nyMidnight(q.to, 1));
  if (before) p.set("before", `${before.raisedAt}_${before.id}`);
  return `/api/v1/flags?${p}`;
}

/** UTC instant of midnight in New York on the given yyyy-mm-dd, plus `addDays` days. */
export function nyMidnight(day: string, addDays = 0) {
  const [y, m, d] = day.split("-").map(Number);
  const utcGuess = Date.UTC(y, m - 1, d + addDays, 5); // 00:00 EST is 05:00 UTC; EDT is an hour earlier
  const ny = new Date(utcGuess).toLocaleString("en-US", { timeZone: "America/New_York", hour: "numeric", hour12: false });
  const hour = Number(ny) % 24;
  return new Date(utcGuess - hour * 3600e3).toISOString();
}

