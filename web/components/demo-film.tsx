"use client";

import { useRef, useState } from "react";
import styles from "./hero.module.css";

export function DemoFilm() {
  const video = useRef<HTMLVideoElement>(null);
  const [started, setStarted] = useState(false);
  const [failed, setFailed] = useState(false);

  function play() {
    const player = video.current;
    if (!player) return;
    player.focus();
    void player.play().catch(() => setFailed(true));
  }

  return (
    <div className={styles.screen}>
      <video
        ref={video}
        className={styles.video}
        controls={started || failed}
        playsInline
        preload="none"
        width={1280}
        height={720}
        poster="/demo/pumpwatch-demo.webp"
        aria-label="Pumpwatch product demo using mock data"
        aria-describedby="demo-description"
        tabIndex={0}
        onPlay={() => setStarted(true)}
        onError={() => setFailed(true)}
      >
        <source src="/demo/pumpwatch-demo.mp4" type="video/mp4" />
        <track kind="captions" src="/demo/pumpwatch-demo.vtt" srcLang="en" label="English" />
        <a href="/demo/pumpwatch-demo.mp4">Download the product demo</a>
      </video>
      {!started && !failed && (
        <button type="button" className={styles.play} onClick={play}>
          <svg width="13" height="13" viewBox="0 0 12 12" aria-hidden="true">
            <path d="M2 1v10l9-5z" fill="currentColor" />
          </svg>
          Play demo
          <span className={styles.duration}>0:16</span>
        </button>
      )}
      {failed && !started && (
        <a className={styles.play} href="/demo/pumpwatch-demo.mp4">Download demo</a>
      )}
      <span aria-hidden="true" className={styles.scan} />
    </div>
  );
}
