"use client";

import { age, type Coverage, type CoverageState } from "@/lib/api";
import { useApi } from "@/lib/use-api";

const LABEL: Record<CoverageState, string> = { reporting: "REPORTING", delayed: "DELAYED", unhealthy: "ERRORS", awaiting: "NO REPORT YET", off: "OFF" };
const TONE: Record<CoverageState, string> = { reporting: "text-white", delayed: "text-yellow", unhealthy: "text-yellow", awaiting: "text-yellow", off: "text-mute" };

/** What the feeds are doing, so an empty flag list reads as a quiet market only when the inputs are reporting. */
export function coverageSummary(c: Coverage | undefined, failed: boolean) {
  if (!c) return failed ? "Feed status unknown: the coverage check failed." : "Checking feeds";
  const on = c.sources.filter((s) => s.state !== "off");
  const bad = on.filter((s) => s.state !== "reporting");
  if (on.length === 0) return "No feeds are configured, so nothing can be flagged.";
  if (bad.length === 0) return `All ${on.length} feeds reporting.`;
  return `Coverage incomplete: ${bad.map((s) => `${s.source} ${LABEL[s.state].toLowerCase()}`).join(", ")}.`;
}

export function CoverageStrip({ refreshKey = 0 }: { refreshKey?: number }) {
  const { data, failed, mode } = useApi<Coverage>("/api/v1/coverage", 30e3, 0, undefined, refreshKey);
  return (
    <details className="border-b border-line px-2 py-1 text-xs">
      <summary className="inline-flex min-h-11 cursor-pointer items-center gap-2 text-mute focus-visible:outline-2 focus-visible:outline-yellow lg:min-h-7">
        FEEDS <span className={data && coverageSummary(data, failed).startsWith("All") ? "text-white" : "text-yellow"}>{coverageSummary(data, failed)}</span>
        {mode === "mock" && <strong className="bg-accent px-1 text-bg">MOCK</strong>}
      </summary>
      {data && (
        <ul className="mb-1 grid grid-cols-[auto_auto_1fr] gap-x-3" aria-label="Feed status">
          {data.sources.map((s) => (
            <li key={s.source} className="contents">
              <span className="text-white">{s.source}</span>
              <span className={TONE[s.state]}>{LABEL[s.state]}</span>
              <span className="text-mute">{s.lastReportAt ? `last report ${age(s.lastReportAt)}` : ""}</span>
            </li>
          ))}
        </ul>
      )}
    </details>
  );
}
