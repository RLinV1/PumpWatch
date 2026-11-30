import type { Timeline } from "@/lib/api";
import { priceLine, priceStatus, type PriceState } from "@/lib/price-line";
import { money } from "@/components/term-panel";

// Score series in plain white, flags as dashed yellow markers (red is for price direction only).
// Text sits in HTML so the SVG can stretch freely.
export function LiveChart({ t, tall = false, price }: { t: Timeline; tall?: boolean; price?: PriceState }) {
  const from = Date.parse(t.from);
  const span = Date.parse(t.to) - from;
  const x = (iso: string) => (((Date.parse(iso) - from) / span) * 100).toFixed(2);
  const y = (v: number) => (100 - Math.min(100, Math.max(0, v))).toFixed(2);
  const line = t.scores.map((s) => `${x(s.at)},${y(s.score)}`).join(" ");
  const to = Date.parse(t.to);
  const status = price ? priceStatus(price, from, to) : undefined;
  const pl = price && status === "ready" && price.data ? priceLine(price.data.bars, from, to) : null;
  const hm = (iso: string) => new Date(iso).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", hour12: false });

  return (
    <div className={tall ? "flex h-full min-h-24 flex-col" : undefined}>
      {price && (
        <div className="mb-1 flex flex-wrap items-center gap-x-4 gap-y-1 font-mono text-xs">
          <span className="text-white">SCORE</span>
          {status === "loading" && <span className="text-mute">PRICE --</span>}
          {status === "unavailable" && <span className="text-yellow">Price unavailable</span>}
          {status === "empty" && <span className="text-mute">No price bars in this window</span>}
          {status === "ready" && <span className="text-cyan">PRICE 5-MIN CLOSE</span>}
          {status === "ready" && price.mode === "mock" && <strong className="bg-accent px-1 text-bg">MOCK</strong>}
        </div>
      )}
      <div className={`relative ${tall ? "min-h-20 flex-1" : "h-48 md:h-60"}`}>
        <svg viewBox="0 0 100 100" preserveAspectRatio="none" className="absolute inset-0 h-full w-full" role="img" aria-label={price ? `Score and price timeline for ${t.ticker}` : `Score timeline for ${t.ticker}`}>
          {[0, 25, 50, 75, 100].map((v) => (
            <line key={v} x1="0" x2="100" y1={y(v)} y2={y(v)} stroke="var(--line)" vectorEffect="non-scaling-stroke" />
          ))}
          {[35, 65].map((v) => (
            <line key={v} x1="0" x2="100" y1={y(v)} y2={y(v)} stroke="var(--accent)" strokeOpacity="0.7" strokeDasharray="2 3" vectorEffect="non-scaling-stroke" />
          ))}
          {t.flags.map((f) => (
            <line key={f.id} x1={x(f.at)} x2={x(f.at)} y1="0" y2="100" stroke="var(--yellow)" strokeWidth="1.5" strokeDasharray="4 3" vectorEffect="non-scaling-stroke" />
          ))}
          {pl && pl.segments.map((points, i) => (
            <polyline key={i} points={points} fill="none" stroke="var(--cyan)" strokeWidth="1.25" strokeLinecap="square" vectorEffect="non-scaling-stroke" />
          ))}
          {t.scores.length > 1 && (
            <polyline points={line} fill="none" stroke="var(--text)" strokeWidth="1.5" vectorEffect="non-scaling-stroke" strokeLinejoin="miter" />
          )}
        </svg>
        <span className="absolute right-1 font-mono text-xs text-accent" style={{ top: `calc(${y(65)}% - 1.2em)` }}>PUMP LIKELY 65</span>
        <span className="absolute right-1 font-mono text-xs text-accent" style={{ top: `calc(${y(35)}% - 1.2em)` }}>WATCH 35</span>
        {pl && (
          <>
            <span className="absolute left-1 font-mono text-xs text-cyan" style={{ top: "10%" }}>{money(pl.high)}</span>
            <span className="absolute left-1 font-mono text-xs text-cyan" style={{ top: "calc(90% - 1.2em)" }}>{money(pl.low)}</span>
          </>
        )}
        {t.scores.length < 2 && (
          <p className="absolute inset-0 grid place-items-center bg-black/80 text-sm text-mute">Not enough points in this window to draw a line.</p>
        )}
      </div>
      <div className="mt-1 flex justify-between font-mono text-xs text-mute">
        <span>{hm(t.from)}</span>
        <span className="text-yellow">{t.flags.length > 0 ? `${t.flags.length} FLAG${t.flags.length > 1 ? "S" : ""}` : ""}</span>
        <span>{hm(t.to)}</span>
      </div>
    </div>
  );
}
