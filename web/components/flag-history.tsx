"use client";

import { useEffect, useRef, useState } from "react";
import { FlagMarkButtons, SavedFlags } from "./flag-marks";
import { Message, Verdict } from "./term-panel";
import { NOTICE, clock, get, stamp, type DataMode, type Flag } from "@/lib/api";
import { PAGE, TICKER, historyPath, type Query } from "@/lib/flag-history";


export function FlagHistory() {
  const [q, setQ] = useState<Query>({ ticker: "", from: "", to: "" });
  const [applied, setApplied] = useState<Query>(q);
  const [flags, setFlags] = useState<Flag[]>([]);
  const [mode, setMode] = useState<DataMode>();
  const [state, setState] = useState<"loading" | "ready" | "failed">("loading");
  const [more, setMore] = useState(false);
  const request = useRef<AbortController | null>(null);

  const load = async (query: Query, after?: Flag) => {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setState("loading");
    try {
      const r = await get<Flag[]>(historyPath(query, after), 8000, controller.signal);
      if (controller.signal.aborted) return;
      setMode(r.mode);
      setFlags((old) => (after ? [...old, ...r.data] : r.data));
      setMore(r.data.length === PAGE);
      setState("ready");
    } catch {
      if (controller.signal.aborted) return;
      // a failed new search must not leave the old results (and their LOAD MORE cursor) under the new filter
      if (!after) { setFlags([]); setMore(false); }
      setState("failed");
    }
  };

  useEffect(() => {
    const start = setTimeout(() => void load({ ticker: "", from: "", to: "" }), 0);
    return () => { clearTimeout(start); request.current?.abort(); };
  }, []);

  const bad = q.ticker.trim() !== "" && !TICKER.test(q.ticker.trim().toUpperCase());
  const order = q.from && q.to && q.from > q.to;
  const search = (e: React.FormEvent) => {
    e.preventDefault();
    if (bad || order) return;
    setApplied(q);
    void load(q);
  };

  return (
    <section aria-labelledby="history-title">
      <h1 id="history-title" className="mt-3 font-display text-5xl font-black uppercase text-accent sm:text-7xl">Flag history</h1>
      <p className="mt-2 text-xs text-mute">Newest first. Dates are New York days (ET). {mode === "mock" ? "MOCK DATA" : mode ? "LIVE DATA" : ""}</p>
      <form onSubmit={search} className="mt-4 flex flex-wrap items-end gap-3 border border-line-strong p-3 text-xs" aria-label="Filter flags">
        <label className="flex flex-col gap-1">
          <span className="text-mute">Ticker</span>
          <input value={q.ticker} onChange={(e) => setQ({ ...q, ticker: e.target.value })} placeholder="any" maxLength={10}
            aria-invalid={bad} className="min-h-11 w-28 border border-line bg-bg px-2 uppercase text-white focus-visible:outline focus-visible:outline-accent" />
        </label>
        <label className="flex flex-col gap-1">
          <span className="text-mute">From</span>
          <input type="date" value={q.from} onChange={(e) => setQ({ ...q, from: e.target.value })}
            className="min-h-11 border border-line bg-bg px-2 text-white focus-visible:outline focus-visible:outline-accent" />
        </label>
        <label className="flex flex-col gap-1">
          <span className="text-mute">To</span>
          <input type="date" value={q.to} onChange={(e) => setQ({ ...q, to: e.target.value })} aria-invalid={!!order}
            className="min-h-11 border border-line bg-bg px-2 text-white focus-visible:outline focus-visible:outline-accent" />
        </label>
        <button type="submit" disabled={bad || !!order} className="min-h-11 border border-accent px-3 text-accent disabled:opacity-50">SEARCH</button>
        {(bad || order) && <p role="alert" className="w-full text-yellow">{bad ? "A ticker is 1 to 10 letters or dots." : "The From day is after the To day."}</p>}
      </form>

      {state === "failed" && flags.length === 0 ? (
        <Message title="Flag history is unavailable" body="The API did not answer. Check that the stack is running, then search again." onRetry={() => void load(applied)} />
      ) : state === "ready" && flags.length === 0 ? (
        <Message title="No flags match" body="Nothing was flagged for this ticker and these days." />
      ) : (
        <ol className="mt-4 divide-y divide-line border-y border-line" aria-label="Flags" aria-busy={state === "loading"}>
          {flags.map((f) => (
            <li key={f.id} className="flex flex-wrap items-center gap-x-3 gap-y-1 py-2 text-sm">
              <a href={`/live/flag?id=${f.id}${mode ? `&mode=${mode}` : ""}`} className="inline-flex min-h-11 items-center font-semibold text-cyan underline">
                {f.ticker}
              </a>
              <span className="text-white">{Math.round(f.evidence.score)}</span>
              <Verdict score={f.evidence.score} />
              <span className="text-xs text-mute">{f.evidence.postCount} posts, {f.evidence.tradeCount} trades</span>
              <FlagMarkButtons flag={f} mode={mode === "mock" ? "mock" : "live"} />
              <time dateTime={f.raisedAt} title={stamp(f.raisedAt)} className="ml-auto text-xs text-mute">
                {stamp(f.raisedAt).replace(/, \d{4},/, ",")}
              </time>
            </li>
          ))}
        </ol>
      )}
      <div className="mt-3 flex items-center gap-3 text-xs">
        {state === "loading" && <p role="status" className="text-mute">Loading flags</p>}
        {state === "failed" && flags.length > 0 && <p role="alert" className="text-yellow">Could not load more. Try again.</p>}
        {more && state !== "loading" && (
          <button type="button" onClick={() => void load(applied, flags.at(-1))} className="min-h-11 border border-line-strong px-3 text-cyan">LOAD MORE</button>
        )}
        {state === "ready" && flags.length > 0 && <span className="text-mute">{flags.length} shown, last at {clock(flags.at(-1)!.raisedAt)}</span>}
      </div>
      <SavedFlags mode={mode === "mock" ? "mock" : "live"} />
      <p className="mt-6 text-xs text-mute">{NOTICE}</p>
    </section>
  );
}
