import type { Metadata } from "next";
import Link from "next/link";
import { ReplayDemo } from "@/components/replay-demo";

export const metadata: Metadata = { title: "Replay demo (synthetic) | Pumpwatch" };

export default function ReplayDemoPage() {
  return (
    <main className="mx-auto w-full max-w-5xl px-4 py-5 md:px-8 md:py-8">
      <nav aria-label="Terminal">
        <Link href="/live" className="inline-flex min-h-11 items-center text-cyan underline">Back to the terminal</Link>
      </nav>
      <ReplayDemo />
    </main>
  );
}
