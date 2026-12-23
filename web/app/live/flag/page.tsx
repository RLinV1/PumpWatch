import type { Metadata } from "next";
import Link from "next/link";
import { Suspense } from "react";
import { FlagTimeline } from "@/components/flag-timeline";
import { NOTICE } from "@/lib/api";

export const metadata: Metadata = { title: "Flag evidence | Pumpwatch" };

export default function FlagPage() {
  return (
    <main className="mx-auto w-full max-w-5xl px-4 py-5 md:px-8 md:py-8">
      <nav aria-label="Terminal">
        <Link href="/live#flags" className="inline-flex min-h-11 items-center text-cyan underline">Back to terminal flags</Link>
      </nav>
      <Suspense fallback={<p role="status">Loading flag evidence</p>}>
        <FlagTimeline />
      </Suspense>
      <p className="mt-8 border-t border-line py-4 text-xs text-mute">{NOTICE}</p>
    </main>
  );
}
