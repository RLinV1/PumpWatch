"use client";

import { useSearchParams } from "next/navigation";
import { useState } from "react";
import { FlagRules } from "./flag-rules";
import { FlagMarkButtons } from "./flag-marks";
import { LiveChart } from "./live-chart";
import { Message, Verdict } from "./term-panel";
import { clock, stamp, type FlagDetail, type Observation, type PriceBars } from "@/lib/api";
import { useApi } from "@/lib/use-api";

function historyRows({ flag, timeline, computedAt }: FlagDetail) {
  const { evidence, raisedAt } = flag;
  const timing = evidence.timing;
  const rows: { at: string; label: string; note?: string; emphasis?: boolean }[] = [];
  const first = timeline.scores[0];
  const change = first && timeline.scores.find((point) => Math.abs(point.score - first.score) >= 10);
  if (first) rows.push({ at: first.at, label: `Opening score of ${Math.round(first.score)}` });
  if (change) rows.push({ at: change.at, label: `Score reached ${Math.round(change.score)}`,
    note: "First change of at least 10 points from the opening score" });

  function observation(label: string, point: Observation | null) {
    if (!point) return;
    let note = "Arrival time unavailable";
    if (point.receivedAt) {
      const late = Date.parse(point.receivedAt) > Date.parse(raisedAt);
      note = `Received at ${clock(point.receivedAt)}${late ? " · Late arrival after window close" : ""}`;
    }
    rows.push({ at: point.at, label, note });
  }
  if (timing) {
    observation("First post in the scored window", timing.firstPost);
    observation("First trade in the scored window", timing.firstTrade);
    observation("Most recent catalyst in the lookback", timing.latestCatalyst);
  }
  const estimate = timing?.estimatedOrganicPosts;
  rows.push({ at: raisedAt, label: `Flag raised · ${evidence.postCount} posts and ${evidence.tradeCount} trades observed`,
    emphasis: true, note: estimate == null ? undefined : `Estimated organic posts in this window · ${estimate.toFixed(1)}` });
  if (computedAt && Date.parse(computedAt) > Date.parse(raisedAt)) {
    rows.push({ at: computedAt, label: "Score recorded", note: "Processing time after the window closed" });
  }
  return rows.sort((a, b) => Date.parse(a.at) - Date.parse(b.at));
}

// Copies this page's address (the exact flag, and its data mode) so a reviewer can share or reopen it.
function CopyLink() {
  const [state, setState] = useState<"idle" | "copied" | "failed">("idle");
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(window.location.href);
      setState("copied");
    } catch {
      setState("failed");
    }
  };
  return (
    <button type="button" onClick={copy} className="min-h-11 border border-line-strong px-2 text-xs text-cyan hover:border-accent focus-visible:outline focus-visible:outline-accent">
      {state === "copied" ? "LINK COPIED" : state === "failed" ? "COPY FAILED" : "COPY LINK"}
    </button>
  );
}

function Evidence({ detail, mock }: { detail: FlagDetail; mock: boolean }) {
  const { flag, timeline, staleSources } = detail;
  const { evidence } = flag;
  const price = useApi<PriceBars>(
    `/api/v1/tickers/${flag.ticker}/bars?from=${encodeURIComponent(timeline.from)}&to=${encodeURIComponent(timeline.to)}`, 3600e3,
  );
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
        <time dateTime={flag.raisedAt} className="text-xs text-mute">{stamp(flag.raisedAt)}</time>
        <CopyLink />
        <FlagMarkButtons flag={flag} mode={mock ? "mock" : "live"} />
      </div>

      <section aria-labelledby="score-trace" className="mt-6 border border-line-strong p-3 sm:p-4">
        <h2 id="score-trace" className="mb-3 font-semibold text-accent">The hour before the flag</h2>
        <LiveChart t={timeline} price={price.mode && (price.mode === "mock") !== mock ? undefined : price} />
      </section>

      <ol className="mt-5 divide-y divide-line border-y border-line" aria-label="Evidence timeline">
        {historyRows(detail).map(({ at, label, note, emphasis }) => (
          <li key={label} className="grid grid-cols-[6.5rem_1fr] gap-3 py-3 sm:grid-cols-[8rem_1fr] sm:px-3">
            <time dateTime={at} title={stamp(at)} className={emphasis ? "text-yellow" : "text-mute"}>{clock(at)}</time>
            <div>
              <span className={emphasis ? "text-yellow" : "text-white"}>{label}</span>
              {note && <p className="mt-1 text-xs text-mute">{note}</p>}
            </div>
          </li>
        ))}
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
          {!evidence.timing && <dd className="text-mute">Observation times were not retained for this flag.</dd>}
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
