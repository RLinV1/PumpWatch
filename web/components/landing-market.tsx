"use client";

import { useEffect, useState, type ReactNode } from "react";
import type { LandingData } from "@/lib/api";

type View = { data: LandingData; Component: typeof import("./live-market").default };

export function LandingMarket({ children }: { children: ReactNode }) {
  const [view, setView] = useState<View | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    let failures = 0;
    const refresh = async () => {
      let next: View | null = null;
      try {
        const { loadLandingData } = await import("@/lib/api");
        if (controller.signal.aborted) return;
        const data = await loadLandingData(2500, controller.signal);
        if (data) {
          const { default: Component } = await import("./live-market");
          next = { data, Component };
        }
      } catch {
        // A failed optional chunk keeps the already-rendered simulation.
      }
      if (controller.signal.aborted) return;
      // one slow poll keeps the live panel; three in a row go back to the simulation
      failures = next ? 0 : failures + 1;
      setView((current) => next ?? (failures >= 3 ? null : current));
      // a background tab waits until it is shown again
      if (document.visibilityState === "hidden") document.addEventListener("visibilitychange", wake);
      else timer = setTimeout(refresh, 30000);
    };
    function wake() {
      if (document.visibilityState === "hidden") return;
      document.removeEventListener("visibilitychange", wake);
      timer = setTimeout(refresh, 0);
    }
    // Start in a task after the first painted frame; the server-rendered simulation is already usable.
    const frame = requestAnimationFrame(() => { timer = setTimeout(refresh, 0); });
    return () => {
      controller.abort();
      cancelAnimationFrame(frame);
      clearTimeout(timer);
      document.removeEventListener("visibilitychange", wake);
    };
  }, []);

  return view ? <view.Component data={view.data} /> : children;
}
