// A number with its sign, rounded first: -0.004 reads "0.00", not "-0.00", and carries no minus or plus.
export function rounded(value: number, digits: number): number {
  const f = 10 ** digits;
  if (!Number.isFinite(value)) return value; // missing data stays NaN, not a zero
  return Math.round(value * f) / f || 0; // `|| 0` turns -0 into 0
}

export function signedNumber(value: number, digits: number): string {
  const r = rounded(value, digits);
  return `${r > 0 ? "+" : ""}${r.toFixed(digits)}`;
}
