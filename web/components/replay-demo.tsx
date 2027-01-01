"use client";

import { useEffect, useState } from "react";
import { LiveChart } from "./live-chart";
import { Verdict } from "./term-panel";
import { NOTICE, clock } from "@/lib/api";
import { EPISODES, EPISODE_MINUTES, SYNTHETIC_LABEL, advance, clampMinute, minuteAt, play, visibleAt, type Playback } from "@/lib/replay-demo";

const TICK_MS = 400; // one synthetic minute per tick

export function ReplayDemo() {
  const [episodeId, setEpisodeId] = useState(EPISODES[0].id);
  const [p, setP] = useState<Playback>({ minute: 0, playing: false });
  const episode = EPISODES.find((e) => e.id === episodeId) ?? EPISODES[0];
  const v = visibleAt(episode, p.minute);

  useEffect(() => {
    if (!p.playing) return;
    const id = setInterval(() => setP((o) => advance(o)), TICK_MS);
    return () => clearInterval(id);
  }, [p.playing]);

  const pick = (id: string) => { setEpisodeId(id); setP({ minute: 0, playing: false }); };

  return (
    <section aria-labelledby="replay-title">
      <p className="mt-3 inline-block bg-accent px-2 py-0.5 text-xs font-bold text-bg">{SYNTHETIC_LABEL}: INVENTED DATA</p>
      <h1 id="replay-title" className="mt-2 font-display text-5xl font-black uppercase text-accent sm:text-7xl">Replay demo</h1>
      <p className="mt-2 max-w-[70ch] text-sm text-mute">Step through a made-up hour and see what the detector could see at each minute. Nothing here is a real stock, and no live data is read.</p>

      <div role="group" aria-label="Episode" className="mt-4 flex flex-wrap gap-2 text-xs">
        {EPISODES.map((e) => (
          <button key={e.id} type="button" aria-pressed={e.id === episode.id} onClick={() => pick(e.id)}
            className={`min-h-11 border px-3 ${e.id === episode.id ? "border-accent text-accent" : "border-line text-mute"}`}>
            {e.title.toUpperCase()}
          </button>
        ))}
      </div>
      <p className="mt-2 text-xs text-mute">{episode.summary}</p>

      <div className="mt-4 border border-line-strong p-3">
        <div className="mb-2 flex flex-wrap items-baseline gap-x-3 gap-y-1">
          <span className="font-semibold text-white">{episode.ticker}</span>
          <span className="font-display text-4xl font-extrabold leading-none text-white">{v.score}</span>
          <Verdict score={v.score} />
          {v.flagged && <strong className="text-yellow">FLAGGED</strong>}
          <span className="ml-auto text-xs text-accent">{SYNTHETIC_LABEL}</span>
        </div>
        <LiveChart t={v.timeline} />
        <div className="mt-3 flex flex-wrap items-center gap-3 text-xs">
          <button type="button" onClick={() => setP((o) => (o.playing ? { ...o, playing: false } : play(o)))}
            className="min-h-11 border border-accent px-3 text-accent">{p.playing ? "PAUSE" : p.minute >= EPISODE_MINUTES ? "REPLAY" : "PLAY"}</button>
          <label className="flex flex-1 items-center gap-2">
            <span className="sr-only">Playback minute</span>
            <input type="range" min={0} max={EPISODE_MINUTES} step={1} value={p.minute}
              onChange={(e) => setP({ minute: clampMinute(Number(e.target.value)), playing: false })}
              aria-valuetext={`Minute ${p.minute} of ${EPISODE_MINUTES}, ${clock(minuteAt(p.minute))}`} className="w-full accent-[var(--accent)]" />
          </label>
          <span className="tabular-nums text-mute">{clock(minuteAt(p.minute))} · minute {p.minute}/{EPISODE_MINUTES}</span>
        </div>
      </div>

      <ol className="mt-4 divide-y divide-line border-y border-line text-sm" aria-label="What happened so far" aria-live="polite">
        {v.events.length === 0 && <li className="py-2 text-xs text-mute">Nothing unusual yet. Press Play or drag the slider.</li>}
        {v.events.map((e) => (
          <li key={e.minute + e.label} className="grid grid-cols-[6.5rem_1fr] gap-3 py-2">
            <time dateTime={minuteAt(e.minute)} className={e.kind === "flag" ? "text-yellow" : "text-mute"}>{clock(minuteAt(e.minute))}</time>
            <span className={e.kind === "flag" ? "text-yellow" : "text-white"}>{e.label}</span>
          </li>
        ))}
      </ol>
      <p className="mt-6 text-xs text-mute">{SYNTHETIC_LABEL}. {NOTICE}</p>
    </section>
  );
}
