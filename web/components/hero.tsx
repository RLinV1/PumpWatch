import { DemoFilm } from "./demo-film";
import { LandingMarket } from "./landing-market";
import { Market } from "./market";
import { btnGhost, btnPrimary } from "@/lib/ui";
import styles from "./hero.module.css";

export function Hero() {
  return (
    <>
      <section className={styles.opening} aria-labelledby="landing-title">
        <div className={styles.grid}>
          <div className={styles.copy}>
            <h1 id="landing-title" className={styles.title}>
              <span>Read the</span>
              <span className={styles.emphasis}>run-up.</span>
            </h1>
            <p className={styles.description}>
              Pumpwatch puts trades, social chatter, news and filings on the same screen.
              When a ticker looks suspicious, see what moved the score.
            </p>
            <div className={styles.actions}>
              <a href="/live" className={btnPrimary}>Open terminal</a>
              <a href="#detector" className={btnGhost}>Try the detector</a>
            </div>
          </div>

          <figure id="demo" className={styles.demo} aria-labelledby="demo-caption">
            <figcaption id="demo-caption" className={styles.caption}>
              <span>Product demo</span>
              <span className={styles.mode}>Mock data</span>
            </figcaption>
            <DemoFilm />
            <p id="demo-description" className={styles.demoDescription}>
              Follow a flagged ticker from its price chart to the evidence behind the score.
            </p>
          </figure>
        </div>
      </section>

      <section className={styles.market} aria-labelledby="market-title">
        <div className={styles.marketHeading}>
          <h2 id="market-title">Watch a ticker move.</h2>
          <a href="#how" className={styles.link}>How signals work</a>
        </div>
        <LandingMarket><Market /></LandingMarket>
      </section>
    </>
  );
}
