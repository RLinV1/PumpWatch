import type { Metadata } from "next";
import Link from "next/link";
import { FlagHistory } from "@/components/flag-history";

export const metadata: Metadata = { title: "Flag history | Pumpwatch" };

export default function FlagHistoryPage() {
  return (
    <main className="mx-auto w-full max-w-5xl px-4 py-5 md:px-8 md:py-8">
      <nav aria-label="Terminal">
        <Link href="/live#flags" className="inline-flex min-h-11 items-center text-cyan underline">Back to terminal flags</Link>
      </nav>
      <FlagHistory />
    </main>
  );
}
