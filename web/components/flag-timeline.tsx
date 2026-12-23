"use client";

import { useSearchParams } from "next/navigation";
import { FlagRules } from "./flag-rules";
import { LiveChart } from "./live-chart";
import { Message, Verdict } from "./term-panel";
import { clock, type FlagDetail, type PriceBars } from "@/lib/api";
import { useApi } from "@/lib/use-api";

function Evidence({ detail, mock }: { detail: FlagDetail; mock: boolean }) {
  const { flag, timeline, staleSources, computedAt } = detail;
  const { evidence } = flag;
  const price = useApi<PriceBars>(
    `/api/v1/tickers/${flag.ticker}/bars?from=${encodeURIComponent(timeline.from)}&to=${encodeURIComponent(timeline.to)}`, 3600e3,
  );
  const first = timeline.scores[0];
  const change = first && timeline.scores.find((point) => Math.abs(point.score - first.score) >= 10);
  const catalyst = evidence.catalyst;

  return (
    <article aria-labelledby="flag-title">
      <h1 id="flag-title" className="mt-3 font-display text-5xl font-black uppercase text-accent sm:text-7xl">
        {flag.ticker} flag
      </h1>
      <div className="mt-3 flex flex-wrap items-center gap-x-4 gap-y-2">
        <strong className="text-white">{Math.round(evidence.score)} / 100</strong>
        <Verdict score={evidence.score} />
        <span className="text-xs text-mute">{mock ? "MOCK DATA" : "LIVE DATA"}</span>
        <time dateTime={flag.raisedAt} className="text-xs text-mute">{new Date(flag.raisedAt).toLocaleString()}</time>
      </div>

      <section aria-labelledby="score-trace" className="mt-6 border border-line-strong p-3 sm:p-4">
        <h2 id="score-trace" className="mb-3 font-semibold text-accent">The hour before the flag</h2>
        <LiveChart t={timeline} price={price.mode && (price.mode === "mock") !== mock ? undefined : price} />
      </section>

      <ol className="mt-5 divide-y divide-line border-y border-line" aria-label="Evidence timeline">
        {first && (
          <li className="grid grid-cols-[7rem_1fr] gap-3 p-3">
            <time dateTime={first.at} className="text-mute">{clock(first.at)}</time>
            <span>First retained score in this view: {Math.round(first.score)}.</span>
          </li>
        )}
        {change && (
          <li className="grid grid-cols-[7rem_1fr] gap-3 p-3">
            <time dateTime={change.at} className="text-mute">{clock(change.at)}</time>
            <span>First score at least 10 points from the opening value: {Math.round(change.score)}.</span>
          </li>
        )}
        <li className="grid grid-cols-[7rem_1fr] gap-3 p-3">
          <time dateTime={flag.raisedAt} className="text-yellow">{clock(flag.raisedAt)}</time>
          <span>Flag raised. The scored window counted {evidence.postCount} posts and {evidence.tradeCount} trades.</span>
        </li>
        {computedAt && Date.parse(computedAt) > Date.parse(flag.raisedAt) && (
          <li className="grid grid-cols-[7rem_1fr] gap-3 p-3">
            <time dateTime={computedAt} className="text-mute">{clock(computedAt)}</time>
            <span>Flag-window score recorded after the event time.</span>
          </li>
        )}
      </ol>

      <dl className="mt-5 space-y-3 text-sm">
        <div>
          <dt className="font-semibold text-accent">Catalyst check</dt>
          <dd>{catalyst ? catalyst.found ? "Possible catalyst found." : "No catalyst found in the lookback." : "No recorded catalyst check."}
            {catalyst?.lookbackStart && catalyst.lookbackEnd && <> Lookback from {clock(catalyst.lookbackStart)} to {clock(catalyst.lookbackEnd)}.</>}
          </dd>
        </div>
        <div>
          <dt className="font-semibold text-accent">Feed freshness at scoring</dt>
          <dd>{staleSources === null ? "No source status was recorded for this flag." :
            staleSources.length ? `Stale sources: ${staleSources.join(", ")}.` : "No feeds were marked stale."}</dd>
          <dd className="text-mute">Arrival times for individual posts, trades and catalysts are unavailable.</dd>
        </div>
      </dl>
      <div className="mt-5">
        <FlagRules evidence={evidence} mock={mock} />
      </div>
    </article>
  );
}

function FlagLookup({ id, expectedMode }: { id: number; expectedMode: string | null }) {
  const { data, done, failed, mode, retry } = useApi<FlagDetail>(`/api/v1/flags/${id}`, 3600e3);
  if (!done) return <p role="status">Loading flag evidence</p>;
  if (failed || !data) return <Message title="Flag unavailable" body="The evidence may have expired or the service may be offline." onRetry={retry} />;
  if (expectedMode && mode !== expectedMode)
    return <Message title="Flag unavailable in this data mode" body="Open the link on the terminal where the flag was recorded." />;
  return <Evidence key={data.flag.id} detail={data} mock={mode === "mock"} />;
}

export function FlagTimeline() {
  const params = useSearchParams();
  const raw = params.get("id") ?? "";
  const id = Number(raw);
  if (!/^\d+$/.test(raw) || !Number.isSafeInteger(id) || id <= 0)
    return <Message title="Invalid flag link" body="Open a flag timeline from the terminal." />;
  return <FlagLookup key={id} id={id} expectedMode={params.get("mode")} />;
}
