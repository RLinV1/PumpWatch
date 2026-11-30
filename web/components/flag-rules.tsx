import type { Flag } from "@/lib/api";
import { ruleNumber, rulePoints } from "@/lib/fired-rules";
import { itemLabel } from "@/lib/sec-items";

export function FlagRules({ evidence, mock }: { evidence: Flag["evidence"]; mock: boolean }) {
  const rules = evidence.rules ?? [];
  const items = evidence.catalyst?.found ? evidence.catalyst.items : [];
  return (
    <div className="space-y-1.5 text-xs">
      {rules.length === 0 ? (
        <p className="text-mute">No rule detail for this flag.</p>
      ) : (
        <div>
          <p className="text-accent">Rules fired{mock ? " (MOCK)" : ""}</p>
          <ul>
            {rules.map((r, i) => (
              <li key={`${r.name}-${i}`} className="flex items-baseline justify-between gap-3 border-t border-line py-0.5 first:border-t-0">
                <span className="min-w-0 break-words">
                  <span className="text-accent">{r.name}</span>{" "}
                  <span className="text-mute">
                    {r.feature} <span className="text-white">{ruleNumber(r.value)}</span>, at least <span className="text-white">{ruleNumber(r.threshold)}</span>
                  </span>
                </span>
                <span className="shrink-0 text-white tabular-nums">{rulePoints(r.points)}</span>
              </li>
            ))}
          </ul>
        </div>
      )}
      {items.length > 0 && (
        <div>
          <p className="text-accent">8-K items</p>
          <ul>
            {items.map((code, i) => (
              <li key={`${code}-${i}`} className="break-words border-t border-line py-0.5 text-white first:border-t-0">{itemLabel(code)}</li>
            ))}
          </ul>
        </div>
      )}
    </div>
  );
}
