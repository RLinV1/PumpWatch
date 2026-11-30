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

export type NotifyResult = "on" | "off" | "session" | "denied" | "unsupported";

let sessionPrefs: string | null = null;

export function readNotifyPrefs(): string | null {
  if (sessionPrefs !== null) return sessionPrefs;
  try {
    return localStorage.getItem(NOTIFY_KEY);
  } catch {
    return sessionPrefs;
  }
}

export function saveNotifyPrefs(prefs: NotifyPrefs): boolean {
  const json = JSON.stringify(prefs);
  let saved = true;
  try {
    localStorage.setItem(NOTIFY_KEY, json);
    sessionPrefs = null;
  } catch {
    sessionPrefs = json;
    saved = false;
  }
  window.dispatchEvent(new Event(NOTIFY_KEY));
  return saved;
}

export function subscribeNotifyPrefs(onChange: () => void) {
  window.addEventListener("storage", onChange);
  window.addEventListener(NOTIFY_KEY, onChange);
  return () => {
    window.removeEventListener("storage", onChange);
    window.removeEventListener(NOTIFY_KEY, onChange);
  };
}

export function notifySupport(): NotifySupport {
  if (typeof Notification === "undefined" || !globalThis.isSecureContext) return "unsupported";
  return Notification.permission;
}

export async function enableNotify(): Promise<NotifyResult> {
  let support = notifySupport();
  if (support === "unsupported") return "unsupported";
  if (support === "default") {
    try {
      support = await Notification.requestPermission();
    } catch {
      return "denied";
    }
  }
  if (support !== "granted") return "denied";
  const saved = saveNotifyPrefs({ ...parseNotifyPrefs(readNotifyPrefs()), enabled: true });
  return saved ? "on" : "session";
}

export function disableNotify(): NotifyResult {
  saveNotifyPrefs({ ...parseNotifyPrefs(readNotifyPrefs()), enabled: false });
  return "off";
}

export function notifyMessage(result: NotifyResult, minScore: number): string {
  switch (result) {
    case "on":
      return `Notifications on for watchlist flags scoring ${minScore} or more.`;
    case "session":
      return "Notifications on for this session only. Allow browser storage to keep the setting.";
    case "off":
      return "Notifications off.";
    case "denied":
      return "Notifications are not allowed for this site. Allow them in your browser's site settings, then try again.";
    case "unsupported":
      return "This browser cannot show notifications here.";
  }
}

export function showFlagNotification(flag: Flag, mode: DataMode | undefined, onPick: (ticker: string) => void): void {
  const { title, options } = notificationFor(flag, mode);
  try {
    const n = new Notification(title, options);
    n.onclick = () => {
      window.focus();
      n.close();
      onPick(flag.ticker);
    };
  } catch {}
}
