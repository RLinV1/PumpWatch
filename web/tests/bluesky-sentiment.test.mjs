import test from "node:test";
import assert from "node:assert/strict";
import { createBlueskySentiment } from "../bluesky-sentiment.mjs";

const START = Date.parse("2026-10-30T14:00:00Z");
const event = (rkey = "one", text = "$GME earnings are strong", at = START) => ({
  kind: "commit", did: "did:plc:private-author", time_us: at * 1000,
  commit: { operation: "create", collection: "app.bsky.feed.post", rkey, record: { text, createdAt: new Date(at).toISOString() } },
});
const deleted = (rkey = "one") => ({ ...event(rkey), commit: { operation: "delete", collection: "app.bsky.feed.post", rkey } });
const settle = async (until) => {
  for (let i = 0; i < 100 && !until(); i++) await new Promise((resolve) => setImmediate(resolve));
  assert.ok(until(), "work must settle");
};
const make = (options = {}) => {
  const sockets = [];
  const service = createBlueskySentiment({
    watchlist: ["GME", "AMC"], enabled: true, now: () => START,
    classify: async () => [{ label: "positive", score: 0.9 }],
    webSocketFactory: (url) => {
      const socket = new EventTarget();
      socket.url = url; socket.closed = false;
      socket.close = () => { socket.closed = true; socket.dispatchEvent(new Event("close")); };
      sockets.push(socket);
      return socket;
    }, ...options,
  });
  return { service, sockets };
};

test("disabled service never loads a model or opens a stream", async () => {
  const { service, sockets } = make({ enabled: false, classify: () => { throw new Error("must not run"); } });
  await service.start();
  assert.equal(service.snapshot("GME").modelStatus, "disabled");
  assert.equal(service.ingest(event()), false);
  assert.equal(sockets.length, 0);
  service.stop();
});

test("stream irony stays separate from tone and is removed with its post", async () => {
  const { service } = make({ classify: async () => [{ label: "positive", irony: true }] });
  await service.start();
  service.ingest(event());
  await settle(() => service.snapshot("GME").total === 1);
  assert.equal(service.snapshot("GME").positive, 1);
  assert.equal(service.snapshot("GME").negative, 0);
  assert.equal(service.snapshot("GME").irony, 1);
  service.ingest(deleted());
  assert.equal(service.snapshot("GME").irony, 0);
  assert.equal(service.snapshot("GME").total, 0);
  service.stop();
});

test("search and live posts share one serial classifier", async () => {
  const pending = [];
  let active = 0, maxActive = 0;
  const { service } = make({ classify: () => { active++; maxActive = Math.max(maxActive, active); return new Promise((resolve) => pending.push(() => { active--; resolve("positive"); })); } });
  await service.start();
  service.ingest(event());
  const search = service.classify("Synthetic search sample");
  await settle(() => pending.length === 1);
  pending.shift()();
  await settle(() => pending.length === 1);
  pending.shift()();
  assert.equal(await search, "positive");
  assert.equal(maxActive, 1);
  assert.equal(service.snapshot("GME").total, 1);
  service.stop();
});

test("selecting a stock outside the watchlist starts collecting its sentiment", async () => {
  const { service } = make();
  await service.start();
  assert.equal(service.ingest(event("before", "$NVDA profits beat expectations")), false);
  assert.equal(service.snapshot("NVDA").total, 0);
  assert.equal(service.ingest(event("after", "$NVDA profits beat expectations")), true);
  await settle(() => service.snapshot("NVDA").total === 1);
  assert.equal(service.snapshot("NVDA").positive, 1);
  service.stop();
});

test("selected stocks expire after an hour without reads", async () => {
  let now = START;
  const { service } = make({ now: () => now });
  await service.start();
  service.snapshot("NVDA");
  assert.equal(service.ingest(event("active", "$NVDA earnings", now)), true);
  await settle(() => service.snapshot("NVDA").total === 1);
  now += 3600001;
  assert.equal(service.ingest(event("expired", "$NVDA earnings", now)), false);
  assert.equal(service.ingest(event("configured", "$GME earnings", now)), true);
  service.stop();
});

test("selection tracking is bounded while preserving the configured watchlist", async () => {
  const { service } = make();
  await service.start();
  for (let i = 0; i < 65; i++) service.snapshot(`Z${String.fromCharCode(65 + Math.floor(i / 26))}${String.fromCharCode(65 + i % 26)}`);
  assert.equal(service.ingest(event("evicted", "$ZAA earnings")), false);
  assert.equal(service.ingest(event("latest", "$ZCM earnings")), true);
  assert.equal(service.ingest(event("configured", "$GME earnings")), true);
  service.stop();
});

test("local classification counts each matching ticker once and exposes no post or author data", async () => {
  let calls = 0;
  const { service, sockets } = make({ classify: async () => { calls++; return [{ label: "positive", score: 0.95 }]; } });
  await service.start();
  sockets[0].dispatchEvent(new Event("open"));
  assert.equal(service.ingest(event("one", "$GME and $AMC sales beat expectations. PRIVATE_POST")), true);
  assert.equal(service.ingest(event("one")), false);
  await settle(() => service.snapshot("GME").total === 1);
  assert.equal(service.snapshot("AMC").positive, 1);
  assert.equal(calls, 1);
  assert.equal(service.snapshot("GME").streamConnected, true);
  const publicData = JSON.stringify(service.snapshot("GME"));
  assert.ok(!publicData.includes("PRIVATE_POST") && !publicData.includes("private-author") && !publicData.includes("did:"));
  assert.match(sockets[0].url, /wantedCollections=app.bsky.feed.post/);
  service.stop();
});

test("rejects off-topic, malformed, stale and future posts before inference", async () => {
  let calls = 0;
  const { service } = make({ classify: async () => { calls++; return "neutral"; } });
  await service.start();
  for (const input of ["{bad", null, {}, event("a", "GME is a nice abbreviation"), event("b", "$AAPL is up"),
    event("c", "$GME profits", START - 3600001), event("d", "$GME profits", START + 300001),
    { ...event("e"), kind: "identity" }]) assert.equal(service.ingest(input), false);
  assert.equal(service.ingest(event("f", "GME earnings look good")), true);
  await settle(() => service.snapshot("GME").total === 1);
  assert.equal(calls, 1);
  service.stop();
});

test("deleted posts are removed and cannot reappear from an in-flight classification", async () => {
  let finish;
  const { service } = make({ classify: () => new Promise((resolve) => { finish = resolve; }) });
  await service.start();
  service.ingest(event());
  await settle(() => !!finish);
  service.ingest(deleted());
  finish("positive");
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(service.snapshot("GME").total, 0);
  service.stop();
  const ready = make().service;
  await ready.start(); ready.ingest(event());
  await settle(() => ready.snapshot("GME").total === 1);
  ready.ingest(deleted());
  assert.equal(ready.snapshot("GME").total, 0);
  ready.stop();
});

test("an older delete leaves a newer sample intact", async (t) => {
  const { service } = make();
  t.after(service.stop);
  await service.start();
  assert.equal(service.ingest(event("one", "$GME earnings", START + 1)), true);
  await settle(() => service.snapshot("GME").total === 1);

  assert.equal(service.ingest(deleted()), false);
  assert.equal(service.snapshot("GME").total, 1);
});

test("a newer update within the same millisecond replaces the earlier sample", async (t) => {
  const { service } = make({ classify: async (text) => text.includes("fell") ? "negative" : "positive" });
  t.after(service.stop);
  await service.start();
  const first = event();
  service.ingest(first);
  await settle(() => service.snapshot("GME").positive === 1);

  const update = event("one", "$GME earnings fell");
  update.commit.operation = "update";
  update.time_us += 1;
  assert.equal(service.ingest(update), true);
  await settle(() => service.snapshot("GME").negative === 1);
  assert.equal(service.snapshot("GME").positive, 0);
});

test("expired samples leave the one-hour aggregate and malformed model labels are never fabricated", async () => {
  let now = START;
  const { service } = make({ now: () => now, classify: async () => "negative" });
  await service.start(); service.ingest(event());
  await settle(() => service.snapshot("GME").negative === 1);
  now += 3600001;
  assert.equal(service.snapshot("GME").total, 0);
  assert.equal(service.snapshot("GME").lastPostAt, null);
  service.stop();
  const invalid = make({ classify: async () => ({ label: "guaranteed profit" }) }).service;
  await invalid.start();
  for (let i = 0; i < 5; i++) invalid.ingest(event(`bad${i}`));
  await settle(() => invalid.snapshot("GME").modelStatus === "error");
  assert.equal(invalid.snapshot("GME").total, 0);
  invalid.stop();
});

test("queue and retained sample limits stay bounded and inference remains serial", async () => {
  let complete, active = 0, maxActive = 0;
  const { service } = make({ maxQueue: 2, maxSamples: 2, classify: async () => {
    active++; maxActive = Math.max(maxActive, active);
    await new Promise((resolve) => { complete = resolve; }); active--; return "positive";
  } });
  await service.start();
  service.ingest(event("one")); await settle(() => !!complete);
  service.ingest(event("two")); service.ingest(event("three"));
  assert.equal(service.ingest(event("four")), false);
  assert.equal(service.snapshot("GME").dropped, 1);
  for (let i = 0; i < 3; i++) {
    const before = complete; complete();
    if (i < 2) await settle(() => complete !== before);
  }
  await settle(() => service.snapshot("GME").total === 2);
  assert.equal(maxActive, 1);
  assert.equal(service.snapshot("GME").total, 2);
  service.stop();
});

test("stop discards pending inference and closes the stream without reconnecting", async () => {
  let finish;
  const { service, sockets } = make({ classify: () => new Promise((resolve) => { finish = resolve; }) });
  await service.start(); service.ingest(event()); await settle(() => !!finish);
  service.stop(); finish("positive");
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(service.snapshot("GME").total, 0);
  assert.equal(service.snapshot("GME").streamConnected, false);
  assert.equal(sockets[0].closed, true);
});

test("stream messages are classified and reconnect resumes from the event cursor", async () => {
  const { service, sockets } = make({ reconnectDelayMs: 5 });
  await service.start();
  const message = new Event("message");
  message.data = JSON.stringify(event());
  sockets[0].dispatchEvent(message);
  await settle(() => service.snapshot("GME").total === 1);
  sockets[0].dispatchEvent(new Event("close"));
  await new Promise((resolve) => setTimeout(resolve, 15));
  assert.equal(sockets.length, 2);
  assert.equal(new URL(sockets[1].url).searchParams.get("cursor"), String(START * 1000));
  service.stop();
  await new Promise((resolve) => setTimeout(resolve, 15));
  assert.equal(sockets.length, 2);
});

test("a stalled inference fails the batch without starting another classifier", async (t) => {
  let calls = 0;
  const { service } = make({ inferenceTimeoutMs: 5, classify: () => { calls++; return new Promise(() => {}); } });
  t.after(service.stop);
  await service.start();
  for (let i = 0; i < 5; i++) service.ingest(event(`p${i}`));
  await new Promise((resolve) => setTimeout(resolve, 400));
  assert.equal(service.snapshot("GME").modelStatus, "error");
  assert.equal(service.snapshot("GME").total, 0);
  assert.equal(service.snapshot("GME").dropped, 5);
  assert.equal(calls, 1);

  service.stop();
  await service.start();
  await assert.rejects(service.classify("new sample"), /unavailable/);
  assert.equal(calls, 1);
});

test("one failed post is skipped, later posts still count, and success resets the failure run", async () => {
  let calls = 0;
  const { service } = make({ classify: async (text) => { calls++; if (text.includes("boom")) throw new Error("model hiccup"); return "positive"; } });
  await service.start();
  // Four failures, a success, four more failures: never five in a row, so the model stays ready.
  for (let i = 0; i < 4; i++) service.ingest(event(`f${i}`, "$GME boom"));
  service.ingest(event("ok1"));
  for (let i = 4; i < 8; i++) service.ingest(event(`f${i}`, "$GME boom"));
  service.ingest(event("ok2"));
  await settle(() => service.snapshot("GME").positive === 2);
  assert.equal(service.snapshot("GME").modelStatus, "ready");
  assert.equal(service.snapshot("GME").dropped, 8);
  assert.equal(calls, 10);
  service.stop();
});

test("an error state recovers on its own once the model answers again", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  let calls = 0;
  const { service } = make({ recoveryDelayMs: 10, classify: async () => { calls++; if (calls <= 5) throw new Error("cold model"); return "positive"; } });
  t.after(service.stop);
  await service.start();
  for (let i = 0; i < 5; i++) service.ingest(event(`e${i}`));
  await settle(() => service.snapshot("GME").modelStatus === "error");
  t.mock.timers.tick(10);
  await settle(() => service.snapshot("GME").modelStatus === "ready");
  assert.equal(service.ingest(event("after")), true);
  await settle(() => service.snapshot("GME").positive === 1);
});

test("a silent stream is replaced, a busy one is kept", async () => {
  let t = START;
  const { service, sockets } = make({ now: () => t, idleTimeoutMs: 20 });
  await service.start();
  sockets[0].dispatchEvent(new Event("open"));
  for (let i = 0; i < 3; i++) { // messages keep it alive
    await new Promise((resolve) => setTimeout(resolve, 25));
    t += 10;
    sockets[0].dispatchEvent(new MessageEvent("message", { data: JSON.stringify(event(`k${i}`)) }));
  }
  assert.equal(sockets[0].closed, false);
  t += 1000; // then nothing arrives
  await new Promise((resolve) => setTimeout(resolve, 60));
  assert.equal(sockets[0].closed, true);
  await new Promise((resolve) => setTimeout(resolve, 1100)); // the first reconnect waits reconnectDelayMs
  assert.equal(sockets.length, 2);
  service.stop();
});

test("share-class cashtags are read whole", async () => {
  const { mentionedTickers } = await import("../ticker-mentions.mjs");
  assert.deepEqual([...mentionedTickers("$BRK.B and $gme.")], ["BRK.B", "GME"]);
  assert.deepEqual([...mentionedTickers("$GME1 and x$AMC")], []);
  assert.deepEqual([...mentionedTickers("BRK.B shares up")].sort(), ["BRK.B"]);
  const { service } = make({ watchlist: ["BRK.B"] });
  await service.start();
  assert.equal(service.ingest(event("brk", "$BRK.B ripping on earnings")), true);
  service.stop();
});

test("recovery replaces a classifier whose call never settles", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  let loads = 0;
  const { service } = make({ classify: undefined, recoveryDelayMs: 10, inferenceTimeoutMs: 5,
    load: async () => { loads++; return loads === 1 ? () => new Promise(() => {}) : async () => "positive"; } });
  t.after(service.stop);
  await service.start();
  service.ingest(event("hung"));
  await settle(() => loads === 1);
  for (let i = 0; i < 20; i++) await new Promise((resolve) => setImmediate(resolve));
  t.mock.timers.tick(5);
  await settle(() => service.snapshot("GME").modelStatus === "error");
  t.mock.timers.tick(10);
  await settle(() => service.snapshot("GME").modelStatus === "ready");
  assert.equal(loads, 2);
  service.ingest(event("after"));
  await settle(() => service.snapshot("GME").positive === 1);
});

test("one client asking for many new stocks replaces only its own picks", async () => {
  const { service } = make();
  await service.start();
  service.snapshot("NVDA", "10.0.0.1"); // a real visitor's pick
  for (let i = 0; i < 64; i++) service.snapshot(`Q${String.fromCharCode(65 + Math.floor(i / 26))}${String.fromCharCode(65 + i % 26)}`, "10.0.0.9");
  assert.equal(service.ingest(event("kept", "$NVDA earnings")), true);
  assert.equal(service.ingest(event("old", "$QAA earnings")), false); // the sprayer's own oldest pick went
  service.stop();
});
