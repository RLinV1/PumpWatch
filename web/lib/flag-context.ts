import type { Flag } from "./api.ts";
import { ruleLine } from "./fired-rules.ts";
import { swingRange } from "./swing.ts";
import { verdictOf } from "./verdict.ts";
import { signedNumber } from "./numbers.ts";

// What the assistant is told about the flag on screen: one plain line, capped to the server's 600 characters.
export function flagContext(f: Flag): string {
  const e = f.evidence;
  const catalyst = e.catalyst ? (e.catalyst.found ? `${e.catalyst.items.length} possible catalyst(s) found, score discounted` : "no catalyst found") : "catalyst check not run";
  const drivers = e.topContributors.map((c) => `${c.featureGroup} (${signedNumber(c.delta, 1)})`).join(", ");
  const swing = f.swing ? `Next-hour swing: ${swingRange(f.swing)}, ${f.swing.regime.toLowerCase()} for this ticker. Size of move, not direction.` : "No next-hour swing forecast yet.";
  const rules = e.rules?.length ? ` Rules fired: ${e.rules.map(ruleLine).join("; ")}.` : "";
  const line = `${f.ticker} flag: score ${Math.round(e.score)} of 100 (${verdictOf(e.score).label}). ${e.postCount} posts, ${e.tradeCount} trades. ${catalyst}. ${swing}${rules}${drivers ? ` Driven by ${drivers}.` : ""}`;
  return line.replace(/[\u0000-\u001f]/g, " ").slice(0, 600);
}
