import type { Swing } from "./api.ts";

export function swingRange(s: Swing): string {
  return `about ${s.median.toFixed(1)}%, up to ${s.upperBand.toFixed(1)}% (high to low)`;
}
