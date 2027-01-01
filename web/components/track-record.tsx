"use client";

import { useState } from "react";
import { OUTCOME_BANDS, type OutcomeBand, type OutcomeSummary } from "@/lib/api";
import { useApi } from "@/lib/use-api";
import { btnGhost } from "@/lib/ui";
import { Panel, Skeleton, dirTone, modeTag } from "@/components/term-panel";
import { signedNumber } from "@/lib/numbers";

const HORIZONS = [{ minutes: 60, label: "1H" }, { minutes: 1440, label: "1D" }, { minutes: 7200, label: "5D" }] as const;
const pct = (n: number, d: number) => (d ? `${Math.round((100 * n) / d)}%` : "n/a");
const ret = (v: number) => `${signedNumber(100 * v, 1)}%`;
const MIN_FLAGS = 20; // fewer than this in a band and its rate is too loose to read (docs/ml/flag-outcomes.md)

// What prices did after past flags, per score band: the detector's own track record on live data.
export function TrackRecordPanel({ refreshKey, active }: { refreshKey: number; active?: boolean }) {
  const state = useApi<OutcomeSummary>("/api/v1/outcomes/summary?days=90", 300000, 0, undefined, refreshKey);
  const [horizon, setHorizon] = useState<(typeof HORIZONS)[number]["minutes"]>(7200);
  const rows: OutcomeBand[] = (state.data?.bands ?? []).filter((b) => b.horizonMinutes === horizon)
    .sort((a, b) => OUTCOME_BANDS.indexOf(a.band as (typeof OUTCOME_BANDS)[number]) - OUTCOME_BANDS.indexOf(b.band as (typeof OUTCOME_BANDS)[number]));
  return (
    <Panel id="track-record" number={8} title="Track record" tag={modeTag(state.mode)} active={active}>
      <div role="group" aria-label="Time after the flag" className="flex border-b border-line text-xs">
        {HORIZONS.map((h) => <button key={h.minutes} type="button" aria-pressed={horizon === h.minutes} onClick={() => setHorizon(h.minutes)}
          className={`min-h-11 flex-1 px-2 font-semibold uppercase lg:min-h-8 ${horizon === h.minutes ? "bg-accent text-bg" : "text-accent hover:bg-line"}`}>{h.label}</button>)}
      </div>
      {!state.done ? <Skeleton rows={3} /> : !state.data ? (
        <div className="space-y-2 p-3 text-xs" role="alert">
          <p className="font-semibold text-accent">Track record is temporarily unavailable.</p>
          <button className={btnGhost} onClick={state.retry}>Retry</button>
        </div>
      ) : (
        <div className="text-xs">
          {state.failed && <p className="px-3 pt-2 text-yellow" role="status">Could not refresh. Showing the last data received.</p>}
          <p className="px-3 py-2 text-mute">
            Flags from the last {state.data.days} days, by score. Fell: down 10% or more from the flag price. Dumped: gave back 25% from the high after the flag.
            {state.mode === "mock" ? " Mock numbers for the demo." : ""}
          </p>
          {rows.length === 0 ? <p className="px-3 pb-3 text-mute">No flag has reached this horizon yet.</p> : <table className="w-full text-left">
            <caption className="sr-only">Flag outcomes by score band</caption>
            <thead className="text-accent"><tr>
              <th scope="col" className="px-3 py-1 font-normal">SCORE</th><th scope="col" className="text-right font-normal">FLAGS</th>
              <th scope="col" className="text-right font-normal">FELL</th><th scope="col" className="text-right font-normal">DUMPED</th>
              <th scope="col" className="px-3 text-right font-normal">MEDIAN</th>
            </tr></thead>
            <tbody>{rows.map((b) => <tr key={b.band} className="border-t border-line">
              <th scope="row" className="px-3 py-1 font-semibold text-white">{b.band}</th>
              <td className="text-right text-white">{b.flags}{b.flags < MIN_FLAGS && <span className="text-mute" title={`Fewer than ${MIN_FLAGS} flags: too few to read the rates`}>*</span>}</td>
              <td className="text-right text-white">{pct(b.fellTenPercent, b.flags)}</td>
              <td className="text-right text-white">{pct(b.dumped, b.flags)}</td>
              <td className={`px-3 text-right ${dirTone(100 * b.medianReturn, 1)}`}>{ret(b.medianReturn)}</td>
            </tr>)}</tbody>
          </table>}
          {rows.some((b) => b.flags < MIN_FLAGS) && <p className="px-3 py-2 text-mute">* Fewer than {MIN_FLAGS} flags: too few to read the rates.</p>}
          <p className="px-3 pb-3 text-mute">A record of past flags, not a forecast or advice.</p>
        </div>
      )}
    </Panel>
  );
}
