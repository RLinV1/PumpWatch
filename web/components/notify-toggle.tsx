"use client";

import { useEffect, useMemo, useRef, useState, useSyncExternalStore } from "react";
import type { DataMode, Flag } from "@/lib/api";
import {
  MIN_SCORES,
  createAlertTracker,
  disableNotify,
  enableNotify,
  markOpen,
  notifyMessage,
  notifySupport,
  parseNotifyPrefs,
  readNotifyPrefs,
  saveNotifyPrefs,
  shouldNotify,
  showFlagNotification,
  subscribeNotifyPrefs,
} from "@/lib/flag-alerts";

export type FlagAlerts = { open: () => void; flag: (f: Flag) => void };

export function useFlagAlerts(symbols: string[], mode: DataMode | undefined, onPick: (ticker: string) => void): FlagAlerts {
  const [tracker] = useState(createAlertTracker);
  const latest = useRef({ symbols, mode, onPick });
  useEffect(() => {
    latest.current = { symbols, mode, onPick };
  });
  return useMemo(
    () => ({
      open: () => markOpen(tracker, Date.now()),
      flag: (f: Flag) => {
        const { symbols: watchlist, mode: dataMode, onPick: pick } = latest.current;
        const notify = shouldNotify(tracker, f, {
          prefs: parseNotifyPrefs(readNotifyPrefs()),
          permission: notifySupport(),
          watchlist,
          now: Date.now(),
        });
        if (notify) showFlagNotification(f, dataMode, pick);
      },
    }),
    [tracker],
  );
}

export function NotifyToggle() {
  const raw = useSyncExternalStore(subscribeNotifyPrefs, readNotifyPrefs, () => null);
  const support = useSyncExternalStore(subscribeNotifyPrefs, notifySupport, () => "unsupported" as const);
  const [message, setMessage] = useState<{ text: string; denied: boolean }>();
  if (support === "unsupported") return null;
  const prefs = parseNotifyPrefs(raw);
  const on = prefs.enabled && support === "granted";

  const toggle = async () => {
    const result = on ? disableNotify() : await enableNotify();
    setMessage({ text: notifyMessage(result, prefs.minScore), denied: result === "denied" });
  };

  return (
    <div className="border-b border-line px-2 py-1 text-xs">
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
        <button
          type="button"
          aria-pressed={on}
          onClick={toggle}
          className={`inline-flex min-h-11 items-center gap-2 border border-accent px-2 font-semibold uppercase tracking-wide active:translate-y-px lg:min-h-7 ${on ? "bg-accent text-bg" : "text-accent hover:bg-accent hover:text-bg"}`}
        >
          Notify me
          <span aria-hidden="true">{on ? "ON" : "OFF"}</span>
        </button>
        <label className="flex items-center gap-2 text-accent">
          Min score
          <select
            value={prefs.minScore}
            onChange={(event) => saveNotifyPrefs({ ...prefs, minScore: Number(event.target.value) })}
            className="min-h-11 border border-line-strong bg-bg px-2 text-white lg:min-h-7"
          >
            {MIN_SCORES.map((score) => (
              <option key={score} value={score}>
                {score}
              </option>
            ))}
          </select>
        </label>
      </div>
      <p role="status" className={`leading-snug ${message?.denied ? "text-yellow" : "text-mute"}${message ? " mt-1" : ""}`}>
        {message?.text}
      </p>
    </div>
  );
}
