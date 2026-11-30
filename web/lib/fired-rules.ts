import type { FiredRule } from "./api.ts";

export function ruleNumber(n: number): string {
  return n.toLocaleString("en-US", { maximumFractionDigits: 3 });
}

export function rulePoints(n: number): string {
  return n.toLocaleString("en-US", { maximumFractionDigits: 1, signDisplay: "exceptZero" });
}

export function ruleLine(r: FiredRule): string {
  return `${r.name} ${rulePoints(r.points)} (${r.feature} ${ruleNumber(r.value)}, at least ${ruleNumber(r.threshold)})`;
}
