"use client";

import { useMemo, useSyncExternalStore } from "react";
import { parseMarks, readMarks, saveMarks, setMark, subscribeMarks, type FlagMark, type MarkFilter, type MarkMode } from "@/lib/flag-marks";

/** This browser's saved and reviewed flags for one data mode; empty while storage is unreadable. */
export function useFlagMarks(mode: MarkMode) {
  const raw = useSyncExternalStore(subscribeMarks, () => readMarks(mode), () => null);
  return useMemo(() => parseMarks(raw), [raw]);
}

type Target = { id: number; ticker: string; raisedAt: string };

export function FlagMarkButtons({ flag, mode }: { flag: Target; mode: MarkMode }) {
  const marks = useFlagMarks(mode);
  const mark = marks.find((m) => m.id === flag.id);
  const toggle = (field: "saved" | "reviewed") => saveMarks(mode, setMark(marks, flag, field, !mark?.[field]));
  const cls = "inline-flex min-h-11 items-center text-xs underline-offset-2 hover:underline focus-visible:outline-2 focus-visible:outline-accent lg:min-h-7";
  return (
    <>
      <button type="button" aria-pressed={mark?.saved ?? false} onClick={() => toggle("saved")} className={`${cls} ${mark?.saved ? "text-accent" : "text-mute"}`}>
        {mark?.saved ? "SAVED" : "SAVE"}<span className="sr-only"> the {flag.ticker} flag</span>
      </button>
      <button type="button" aria-pressed={mark?.reviewed ?? false} onClick={() => toggle("reviewed")} className={`${cls} ${mark?.reviewed ? "text-accent" : "text-mute"}`}>
        {mark?.reviewed ? "REVIEWED" : "MARK REVIEWED"}<span className="sr-only"> for the {flag.ticker} flag</span>
      </button>
    </>
  );
}

export function MarkFilterBar({ value, onChange, counts }: { value: MarkFilter; onChange: (f: MarkFilter) => void; counts: Record<MarkFilter, number> }) {
  const options: [MarkFilter, string][] = [["all", "ALL"], ["saved", "SAVED"], ["unreviewed", "UNREVIEWED"]];
  return (
    <div role="group" aria-label="Show flags" className="flex flex-wrap gap-2 px-2 py-1 text-xs">
      {options.map(([f, label]) => (
        <button key={f} type="button" aria-pressed={value === f} onClick={() => onChange(f)}
          className={`min-h-11 border px-2 lg:min-h-7 ${value === f ? "border-accent text-accent" : "border-line text-mute"}`}>
          {label} {counts[f]}
        </button>
      ))}
    </div>
  );
}

/** Saved flags, newest first, with links that reopen each one after it leaves the live feed. */
export function SavedFlags({ mode }: { mode: MarkMode }) {
  const saved = useFlagMarks(mode).filter((m: FlagMark) => m.saved).sort((a, b) => Date.parse(b.raisedAt) - Date.parse(a.raisedAt));
  return (
    <section aria-labelledby="saved-title" className="mt-6">
      <h2 id="saved-title" className="font-semibold text-accent">Saved in this browser{mode === "mock" ? " (mock data)" : ""}</h2>
      {saved.length === 0 ? (
        <p className="mt-1 text-xs text-mute">No saved flags. Use Save on a flag to keep it here.</p>
      ) : (
        <ul className="mt-2 divide-y divide-line border-y border-line text-sm">
          {saved.map((m) => (
            <li key={m.id} className="flex flex-wrap items-center gap-x-3 py-1">
              <a href={`/live/flag?id=${m.id}&mode=${mode}`} className="inline-flex min-h-11 items-center font-semibold text-cyan underline">{m.ticker}</a>
              {m.reviewed && <span className="text-xs text-accent">REVIEWED</span>}
              <span className="ml-auto text-xs text-mute">{new Date(m.raisedAt).toLocaleString("en-US", { timeZone: "America/New_York", month: "short", day: "numeric", hour: "numeric", minute: "2-digit" })} ET</span>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
