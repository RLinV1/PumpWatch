/**
 * Wait before the next poll after `failures` failures in a row. The first retry comes soon (5 s, or the poll itself
 * if shorter); later ones double up to the usual poll or a minute, whichever is shorter, so an outage or a missing
 * feed does not hold every panel at one request every 5 s. A server's Retry-After is honoured.
 */
export function retryDelay(ms: number, failures: number, retryAfterMs?: number) {
  const first = Math.min(ms, 5000);
  const delay = Math.min(first * 2 ** Math.max(0, failures - 1), Math.max(first, Math.min(ms, 60_000)));
  return retryAfterMs ? Math.max(delay, retryAfterMs) : delay;
}
