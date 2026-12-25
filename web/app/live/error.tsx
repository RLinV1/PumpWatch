"use client";

// One panel that throws while rendering would otherwise replace the whole terminal with the framework's error page.
export default function LiveError({ reset }: { error: Error; reset: () => void }) {
  return (
    <main className="min-h-screen bg-bg p-6 font-mono text-accent">
      <p>The terminal hit an error while drawing. Your watchlist and settings are kept.</p>
      <button type="button" onClick={reset} className="mt-4 border border-line-strong px-3 py-1 text-yellow hover:bg-accent hover:text-bg">
        RELOAD TERMINAL
      </button>
    </main>
  );
}
