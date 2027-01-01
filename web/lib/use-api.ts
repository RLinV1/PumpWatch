"use client";

import { createContext, useCallback, useContext, useEffect, useRef, useState } from "react";
import { ApiError, get, type DataMode } from "./api";
import { retryDelay } from "./retry";

type State<T> = { path?: string; data?: T; notice?: string; mode?: DataMode; failed: boolean; done: boolean };

// False inside a panel the workspace hides: it keeps its last data and fetches again as soon as it is shown.
export const PanelShown = createContext(true);

const hidden = () => typeof document !== "undefined" && document.visibilityState === "hidden";

// Fetches after first paint, polls, and keeps the last good data when a poll fails. A background tab does not poll;
// it fetches once when it is shown again. Data from an earlier path is never shown under a new one.
export function useApi<T>(path: string, ms: number, nonce = 0, windowH?: number, refreshKey = 0) {
  const [s, setS] = useState<State<T>>({ failed: false, done: false });
  const refresh = useRef<() => void>(() => {});
  const requestedRefresh = useRef(refreshKey);
  const retry = useCallback(() => refresh.current(), []);
  const shown = useContext(PanelShown);
  useEffect(() => {
    if (!path || !shown) return; // an empty path means nothing to fetch yet; a hidden panel waits
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    let pending = false;
    let queued = false;
    let sleeping = false;
    let failures = 0;
    const run = async () => {
      if (controller.signal.aborted) return;
      if (hidden()) { sleeping = true; clearTimeout(timer); return; }
      if (pending) { queued = true; return; }
      pending = true;
      clearTimeout(timer);
      let p = path;
      if (windowH) {
        const to = new Date();
        p += `?from=${new Date(+to - windowH * 3600e3).toISOString()}&to=${to.toISOString()}`;
      }
      let delay = ms;
      try {
        const r = await get<T>(p, 6000, controller.signal);
        failures = 0;
        if (!controller.signal.aborted) setS({ path, data: r.data, notice: r.notice, mode: r.mode, failed: false, done: true });
      } catch (e) {
        failures++;
        delay = retryDelay(ms, failures, e instanceof ApiError ? e.retryAfterMs : undefined);
        if (!controller.signal.aborted) setS((o) => (o.path === path ? { ...o, failed: true, done: true } : { path, failed: true, done: true }));
      }
      pending = false;
      if (!controller.signal.aborted) {
        timer = setTimeout(run, queued ? 0 : delay);
        queued = false;
      }
    };
    const onVisible = () => { if (sleeping && !hidden()) { sleeping = false; void run(); } };
    refresh.current = () => { void run(); };
    if (typeof document !== "undefined") document.addEventListener("visibilitychange", onVisible);
    run();
    return () => {
      controller.abort();
      clearTimeout(timer);
      if (typeof document !== "undefined") document.removeEventListener("visibilitychange", onVisible);
    };
  }, [path, ms, nonce, windowH, shown]);
  useEffect(() => {
    if (requestedRefresh.current === refreshKey) return;
    requestedRefresh.current = refreshKey;
    retry();
  }, [refreshKey, retry]);
  // until the new path answers, report nothing rather than the old path's data under the new title
  if (s.path !== undefined && s.path !== path) return { failed: false, done: false, retry } as State<T> & { retry: () => void };
  return { ...s, retry };
}

