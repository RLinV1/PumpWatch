import { Contrast } from "@/components/contrast";
import { Detector } from "@/components/detector";
import { Feeds } from "@/components/feeds";
import { Hero } from "@/components/hero";
import { ScrollProgress } from "@/components/scroll-progress";
import { Story } from "@/components/story";
import { REPO_URL } from "@/lib/ui";

const NAV = [
  { label: "Demo", href: "#demo" },
  { label: "Detector", href: "#detector" },
  { label: "Terminal", href: "/live" },
  { label: "GitHub", href: REPO_URL },
];

export default function Home() {
  return (
    <>
      <header className="fixed inset-x-0 top-0 z-40 border-b border-accent bg-bg">
        <nav aria-label="Primary" className="mx-auto flex h-12 max-w-[1500px] items-stretch justify-between px-4 md:px-8">
          <a href="#" className="flex items-center font-display text-3xl font-black uppercase leading-none tracking-wide text-accent">
            Pumpwatch
          </a>
          <ul className="flex items-stretch text-xs">
            {NAV.map((n) => (
              <li key={n.href} className={n.href === REPO_URL ? "hidden sm:flex" : "flex"}>
                <a href={n.href} className="flex min-w-11 items-center px-2 uppercase text-white hover:bg-accent hover:text-bg sm:px-3.5">
                  {n.label}
                </a>
              </li>
            ))}
          </ul>
        </nav>
        <ScrollProgress />
      </header>

      <main>
        <Hero />
        <Feeds />
        <Story />
        <Detector />
        <Contrast />
      </main>

      <footer className="border-t border-accent py-6">
        <div className="mx-auto grid max-w-[1500px] gap-2 px-4 text-xs text-mute md:grid-cols-2 md:px-8">
          <p>The market panel is labeled live, mock or simulated. Interactive examples elsewhere on this page use invented data.</p>
          <p className="md:text-right">
            Risk signal only. Not investment advice. Pumpwatch connects to no broker and is a non-commercial project.
          </p>
        </div>
      </footer>
    </>
  );
}
