// A read-only replay demo with invented data. Two synthetic episodes, built here in code: nothing is fetched, no
// operator replay is started and no alert is sent. Every screen that shows them carries the SYNTHETIC label.
import type { Timeline } from "./api";

export const SYNTHETIC_LABEL = "SYNTHETIC EPISODE";
export const EPISODE_MINUTES = 60;
const START = Date.parse("2026-01-06T15:00:00Z"); // 10:00 ET, a fixed made-up morning
const MIN = 60_000;

export type DemoEvent = { minute: number; label: string; kind: "social" | "trade" | "catalyst" | "flag" | "outcome" };
export type Episode = { id: string; ticker: string; title: string; summary: string; scores: number[]; flagMinute: number | null; events: DemoEvent[] };

const curve = (f: (m: number) => number) => Array.from({ length: EPISODE_MINUTES + 1 }, (_, m) => Math.round(Math.max(0, Math.min(100, f(m)))));
const rise = (m: number, from: number, to: number, a: number, b: number) => (m <= a ? from : m >= b ? to : from + ((to - from) * (m - a)) / (b - a));

export const EPISODES: Episode[] = [
  {
    id: "pump", ticker: "SYNPUMP", title: "Coordinated pump",
    summary: "New accounts post copy-paste hype, volume follows, and nothing in the news explains it. The score crosses the flag line.",
    scores: curve((m) => (m < 36 ? rise(m, 9, 82, 16, 36) : rise(m, 82, 40, 40, 60))),
    flagMinute: 32,
    events: [
      { minute: 16, kind: "social", label: "Accounts under 30 days old start posting the ticker" },
      { minute: 22, kind: "social", label: "Near-identical posts reach 40% of mentions" },
      { minute: 27, kind: "trade", label: "Volume runs at 6 times its normal rate for this hour" },
      { minute: 32, kind: "flag", label: "Flag raised: no filing or headline found in the lookback" },
      { minute: 48, kind: "outcome", label: "Price gives back 30% from its high" },
    ],
  },
  {
    id: "news", ticker: "SYNNEWS", title: "News-driven move",
    summary: "A filing lands first, then established accounts discuss it and volume rises. The catalyst discount keeps the score under the flag line.",
    scores: curve((m) => (m < 34 ? rise(m, 8, 58, 20, 34) : rise(m, 58, 44, 40, 60))),
    flagMinute: null,
    events: [
      { minute: 20, kind: "catalyst", label: "8-K filing: merger agreement announced" },
      { minute: 24, kind: "social", label: "Posts rise, mostly from established accounts in their own words" },
      { minute: 28, kind: "trade", label: "Volume runs at 4 times its normal rate for this hour" },
      { minute: 34, kind: "catalyst", label: "Score discounted for the catalyst and stays under the flag line" },
      { minute: 50, kind: "outcome", label: "Price holds most of the move" },
    ],
  },
];

export const minuteAt = (m: number) => new Date(START + m * MIN).toISOString();

/** Keeps a playback time inside the episode, whole minutes only. */
export function clampMinute(m: number) {
  return Number.isFinite(m) ? Math.max(0, Math.min(EPISODE_MINUTES, Math.floor(m))) : 0;
}

/** What could be seen at minute `m`: the score so far, flags raised by then and the events already happened. */
export function visibleAt(e: Episode, m: number): { timeline: Timeline; events: DemoEvent[]; score: number; flagged: boolean } {
  const t = clampMinute(m);
  const flagged = e.flagMinute !== null && e.flagMinute <= t;
  return {
    timeline: {
      ticker: e.ticker, from: minuteAt(0), to: minuteAt(EPISODE_MINUTES),
      scores: e.scores.slice(0, t + 1).map((score, i) => ({ at: minuteAt(i), score, modelVersion: "synthetic-demo" })),
      flags: flagged ? [{ id: 1, at: minuteAt(e.flagMinute!), score: e.scores[e.flagMinute!] }] : [],
    },
    events: e.events.filter((ev) => ev.minute <= t).sort((a, b) => a.minute - b.minute),
    score: e.scores[t],
    flagged,
  };
}

export type Playback = { minute: number; playing: boolean };

/** One tick of playback: a paused player holds its time; at the end it stops. */
export function advance(p: Playback, minutes = 1): Playback {
  if (!p.playing) return p;
  const next = clampMinute(p.minute + minutes);
  return { minute: next, playing: next < EPISODE_MINUTES };
}

/** Play from the start again when playback already reached the end. */
export function play(p: Playback): Playback {
  return { minute: p.minute >= EPISODE_MINUTES ? 0 : p.minute, playing: true };
}
