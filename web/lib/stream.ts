// A flag stream that comes back after the server refuses it. A browser reconnects an EventSource by itself after a
// dropped connection, but after an HTTP error (503 "too many open streams", a 502 while the backend restarts) it
// closes the stream for good. Then a new one is opened after a growing delay: 2 s, 4 s, ... up to a minute.
type Source = Pick<EventSource, "readyState" | "close" | "addEventListener"> & {
  onopen: ((this: EventSource, ev: Event) => unknown) | null;
  onerror: ((this: EventSource, ev: Event) => unknown) | null;
};

export type StreamHandlers = { open: () => void; error: () => void; flag: (data: string) => void };

export const FIRST_RETRY_MS = 2000;
export const MAX_RETRY_MS = 60000;
const CLOSED = 2; // EventSource.CLOSED, which does not exist outside a browser

export function openFlagStream(url: string, on: StreamHandlers,
  create: (url: string) => Source = (u) => new EventSource(u) as Source,
  timers: { set: (fn: () => void, ms: number) => unknown; clear: (t: unknown) => void } = {
    set: (fn, ms) => setTimeout(fn, ms), clear: (t) => clearTimeout(t as ReturnType<typeof setTimeout>),
  }) {
  let source: Source | undefined, timer: unknown, wait = FIRST_RETRY_MS, stopped = false;
  const connect = () => {
    timer = undefined;
    if (stopped) return;
    const es = create(url);
    source = es;
    es.onopen = () => { wait = FIRST_RETRY_MS; on.open(); };
    es.onerror = () => {
      on.error();
      if (stopped || es.readyState !== CLOSED || timer !== undefined) return;
      es.close();
      timer = timers.set(connect, wait);
      wait = Math.min(wait * 2, MAX_RETRY_MS);
    };
    es.addEventListener("flag", (e) => on.flag((e as MessageEvent).data));
  };
  connect();
  return () => { stopped = true; if (timer !== undefined) timers.clear(timer); source?.close(); };
}
