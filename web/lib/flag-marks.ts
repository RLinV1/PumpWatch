// Saved and reviewed flags, kept in this browser only. Never sent to the API and never used for scoring or training.
// Each data mode has its own list, so a mock or replay flag id can never mark a live flag with the same number.

export type FlagMark = { id: number; ticker: string; raisedAt: string; saved: boolean; reviewed: boolean };
export type MarkMode = "live" | "mock";

export const MAX_MARKS = 200;
const TICKER = /^[A-Z.]{1,10}$/;
const key = (mode: MarkMode) => `pumpwatch:flag-marks:${mode}`;
const EVENT = "pumpwatch:flag-marks";

function valid(m: unknown): m is FlagMark {
  if (!m || typeof m !== "object") return false;
  const x = m as FlagMark;
  return Number.isSafeInteger(x.id) && x.id > 0 && typeof x.ticker === "string" && TICKER.test(x.ticker)
    && typeof x.raisedAt === "string" && Number.isFinite(Date.parse(x.raisedAt))
    && typeof x.saved === "boolean" && typeof x.reviewed === "boolean";
}

/** Corrupt or foreign data reads as an empty list; bad entries are dropped, the rest kept. */
export function parseMarks(raw: string | null): FlagMark[] {
  try {
    const value: unknown = JSON.parse(raw ?? "[]");
    if (!Array.isArray(value)) return [];
    const seen = new Set<number>();
    return value.filter(valid).filter((m) => !seen.has(m.id) && seen.add(m.id)).slice(0, MAX_MARKS);
  } catch {
    return [];
  }
}

/**
 * Sets one flag's saved or reviewed state. A flag with neither is forgotten. Past {@link MAX_MARKS} the oldest
 * reviewed flag that is not saved goes first, then the oldest of the rest.
 */
export function setMark(marks: FlagMark[], flag: { id: number; ticker: string; raisedAt: string }, field: "saved" | "reviewed", on: boolean): FlagMark[] {
  const old = marks.find((m) => m.id === flag.id);
  const next: FlagMark = { id: flag.id, ticker: flag.ticker, raisedAt: flag.raisedAt, saved: old?.saved ?? false, reviewed: old?.reviewed ?? false, [field]: on };
  const rest = marks.filter((m) => m.id !== flag.id);
  const list = next.saved || next.reviewed ? [next, ...rest] : rest;
  while (list.length > MAX_MARKS) {
    const byAge = (a: FlagMark, b: FlagMark) => Date.parse(a.raisedAt) - Date.parse(b.raisedAt);
    const drop = [...list].filter((m) => !m.saved).sort(byAge)[0] ?? [...list].sort(byAge)[0];
    list.splice(list.indexOf(drop), 1);
  }
  return list;
}

export function readMarks(mode: MarkMode): string | null {
  try { return localStorage.getItem(key(mode)); } catch { return null; }
}

export function subscribeMarks(onChange: () => void) {
  window.addEventListener("storage", onChange);
  window.addEventListener(EVENT, onChange);
  return () => {
    window.removeEventListener("storage", onChange);
    window.removeEventListener(EVENT, onChange);
  };
}

/** False when the browser refuses storage (private mode, quota); the caller keeps working without marks. */
export function saveMarks(mode: MarkMode, marks: FlagMark[]): boolean {
  try {
    localStorage.setItem(key(mode), JSON.stringify(marks));
    window.dispatchEvent(new Event(EVENT));
    return true;
  } catch {
    return false;
  }
}

export type MarkFilter = "all" | "saved" | "unreviewed";

export function applyFilter<T extends { id: number }>(flags: T[], marks: FlagMark[], filter: MarkFilter): T[] {
  if (filter === "all") return flags;
  const byId = new Map(marks.map((m) => [m.id, m]));
  return flags.filter((f) => (filter === "saved" ? byId.get(f.id)?.saved === true : byId.get(f.id)?.reviewed !== true));
}
