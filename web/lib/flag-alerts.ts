import { NOTICE } from "./api.ts";
import type { DataMode, Flag } from "./api.ts";
import { verdictOf } from "./verdict.ts";

export const NOTIFY_KEY = "pumpwatch:notify:v1";
export const MIN_SCORES = [50, 65, 80] as const;
export const DEFAULT_MIN_SCORE = 65;
export const SETTLE_MS = 3000;

export type NotifyPrefs = { enabled: boolean; minScore: number };
export type NotifySupport = "unsupported" | "default" | "granted" | "denied";
export type AlertTracker = { seen: Set<number>; quietUntil: number };

const OFF: NotifyPrefs = { enabled: false, minScore: DEFAULT_MIN_SCORE };

export function parseNotifyPrefs(raw: string | null): NotifyPrefs {
  if (raw === null) return { ...OFF };
  try {
    const v = JSON.parse(raw);
    if (v && typeof v.enabled === "boolean" && (MIN_SCORES as readonly number[]).includes(v.minScore)) {
      return { enabled: v.enabled, minScore: v.minScore };
    }
  } catch {}
  return { ...OFF };
}

export function createAlertTracker(): AlertTracker {
  return { seen: new Set(), quietUntil: Number.POSITIVE_INFINITY };
}

export function markOpen(tracker: AlertTracker, now: number): void {
  tracker.quietUntil = now + SETTLE_MS;
}

export function shouldNotify(
  tracker: AlertTracker,
  flag: Flag,
  context: { prefs: NotifyPrefs; permission: NotifySupport; watchlist: string[]; now: number },
): boolean {
  const isNew = !tracker.seen.has(flag.id);
  tracker.seen.add(flag.id);
  return (
    isNew &&
    context.now >= tracker.quietUntil &&
    context.prefs.enabled &&
    context.permission === "granted" &&
    context.watchlist.includes(flag.ticker) &&
    flag.evidence.score >= context.prefs.minScore
  );
}

export function notificationFor(flag: Flag, mode: DataMode | undefined): { title: string; options: { body: string; tag: string } } {
  const { score, postCount, tradeCount } = flag.evidence;
  return {
    title: `${mode === "live" ? "" : "MOCK "}${flag.ticker} flag: ${Math.round(score)} ${verdictOf(score).label}`,
    options: { body: `${postCount} posts, ${tradeCount} trades. ${NOTICE}`, tag: `pumpwatch-flag-${flag.id}` },
  };
}
