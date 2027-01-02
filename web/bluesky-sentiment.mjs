import { SYMBOL } from "./tickers.mjs";
import { createHash } from "node:crypto";
import { fileURLToPath } from "node:url";
import { mentionedTickers } from "./ticker-mentions.mjs";
import { SOCIAL_MODEL, IRONY_MODEL, loadSocialClassifier } from "./text-models.mjs";

const MODEL = SOCIAL_MODEL.id;
const WINDOW = 3600000;
const MAX_FAILURES = 5;
const LABELS = new Set(["positive", "negative", "neutral"]);

// SENTIMENT_MODEL_DIR lets the Docker image keep the weights it downloaded at build time (see scripts/fetch-sentiment-model.mjs).
export const MODEL_CACHE_DIR = process.env.SENTIMENT_MODEL_DIR || fileURLToPath(new URL("../.playwright-mcp/sentiment-model-cache/", import.meta.url));
export const MODEL_NAME = "FinTwitBERT";

export async function loadClassifier(cacheDir = MODEL_CACHE_DIR) {
  return loadSocialClassifier(cacheDir);
}

// Public posts are classified locally. Only hashed record ids and per-ticker labels survive inference in memory.
const MAX_SELECTED_PER_CLIENT = 8;

export function createBlueskySentiment({
  watchlist = [], enabled = false, classify: injectedClassifier,
  webSocketFactory = (url) => new WebSocket(url), now = Date.now,
  cacheDir = MODEL_CACHE_DIR, load = loadClassifier,
  maxQueue = 64, maxSamples = 10000, inferenceTimeoutMs = 10000,
  reconnectDelayMs = 1000, recoveryDelayMs = 30000, idleTimeoutMs = 90000,
} = {}) {
  const tickers = new Set(watchlist.filter((ticker) => typeof ticker === "string" && SYMBOL.test(ticker)));
  const selectedTickers = new Map();
  if (![maxQueue, maxSamples, inferenceTimeoutMs, reconnectDelayMs, recoveryDelayMs, idleTimeoutMs].every((n) => Number.isSafeInteger(n) && n > 0))
    throw new Error("Invalid sentiment limits");
  const records = new Map();
  const queue = [];
  let classifier = injectedClassifier;
  let modelStatus = enabled ? "loading" : "disabled";
  let running = false, connected = false, busy = false, generation = 0, dropped = 0;
  let socket, reconnectTimer, connectTimer, idleTimer, startPromise, cursor, reconnects = 0, lastMessageAt = 0;
  let inference = Promise.resolve(), queuedInference = 0, failures = 0;
  let busyWith; // the classifier instance that is running a call right now
  let recoveryTimer, recoveries = 0;

  // An error is not final: a slow container or a cold model can trip it once. Restart with a growing delay
  // (30 s, 60 s, ... up to ten times the base) until the model answers again.
  function markError(epoch) {
    if (!running || epoch !== generation) return;
    modelStatus = "error";
    if (recoveryTimer) return;
    const delay = Math.min(recoveryDelayMs * 2 ** recoveries, recoveryDelayMs * 10);
    recoveries++;
    recoveryTimer = setTimeout(() => {
      recoveryTimer = undefined;
      if (!running || epoch !== generation || modelStatus !== "error") return;
      // A call that never settles would keep this classifier busy forever, so load a fresh one instead.
      if (busyWith) { classifier = injectedClassifier; busyWith = undefined; }
      stop();
      void start();
    }, delay);
    recoveryTimer.unref?.();
  }

  function prune() {
    const cutoff = now() - WINDOW;
    for (const [ticker, selection] of selectedTickers) {
      if (selection.at < cutoff) selectedTickers.delete(ticker);
    }
    let samples = 0;
    for (const [id, record] of records) {
      if (record.at < cutoff) records.delete(id);
      else if (record.label) samples++;
    }
    for (const [id, record] of records) {
      if (samples <= maxSamples && records.size <= maxSamples + maxQueue + 1) break;
      if (record.label || record.deleted) {
        records.delete(id);
        if (record.label) { samples--; dropped++; }
      }
    }
  }

  function matching(text) {
    return [...mentionedTickers(text)].filter((ticker) => tickers.has(ticker) || selectedTickers.has(ticker));
  }

  async function analyze(text) {
    if (!enabled || !running || modelStatus !== "ready" || typeof text !== "string" || !text.length || queuedInference >= maxQueue)
      throw new Error("Sentiment classifier unavailable");
    queuedInference++;
    const epoch = generation;
    const task = inference.then(async () => {
      let timer;
      try {
        if (!running || epoch !== generation || modelStatus !== "ready" || busyWith)
          throw new Error("Sentiment classifier unavailable");
        const mine = classifier;
        busyWith = mine;
        const work = Promise.resolve().then(() => mine(text)).finally(() => { if (busyWith === mine) busyWith = undefined; });
        const prediction = await Promise.race([work, new Promise((_, reject) => {
          timer = setTimeout(() => {
            markError(epoch);
            reject(new Error("Sentiment inference timed out"));
          }, inferenceTimeoutMs);
          timer.unref?.();
        })]);
        const result = Array.isArray(prediction) ? prediction[0] : prediction;
        const label = typeof result === "string" ? result.toLowerCase() : result?.label?.toLowerCase();
        if (!LABELS.has(label)) throw new Error("Invalid sentiment prediction");
        failures = 0; recoveries = 0;
        return { label, irony: result?.irony === true };
      } catch (error) {
        if (running && epoch === generation && ++failures >= MAX_FAILURES) markError(epoch);
        throw error;
      } finally { text = ""; queuedInference--; clearTimeout(timer); }
    });
    inference = task.catch(() => {});
    return task;
  }

  async function classify(text) { return (await analyze(text)).label; }

  async function drain() {
    if (busy || !running || modelStatus !== "ready") return;
    busy = true;
    const epoch = generation;
    try {
      while (running && epoch === generation && modelStatus === "ready" && queue.length) {
        const item = queue.shift();
        if (records.get(item.id) !== item.record || item.record.at < now() - WINDOW) continue;
        try {
          const work = analyze(item.text);
          item.text = "";
          const result = await work;
          if (running && epoch === generation && records.get(item.id) === item.record) {
            item.record.label = result.label;
            item.record.irony = result.irony;
          }
          prune();
        } catch {
          if (running && epoch === generation && modelStatus === "error") {
            dropped += 1 + queue.length;
            for (const pending of queue.splice(0)) {
              pending.text = "";
              if (records.get(pending.id) === pending.record) records.delete(pending.id);
            }
            if (records.get(item.id) === item.record) records.delete(item.id);
          } else if (running && epoch === generation) {
            dropped++;
            if (records.get(item.id) === item.record) records.delete(item.id);
          }
        } finally {
          item.text = "";
        }
      }
    } finally { busy = false; }
  }

  function ingest(input) {
    if (!enabled || !running || modelStatus !== "ready") return false;
    let event = input;
    if (typeof event === "string") {
      if (event.length > 1000000) return false;
      try { event = JSON.parse(event); } catch { return false; }
    }
    const commit = event?.commit;
    if (!event || event.kind !== "commit" || typeof event.did !== "string" || event.did.length > 256
      || !event.did.startsWith("did:") || commit?.collection !== "app.bsky.feed.post"
      || typeof commit.rkey !== "string" || !commit.rkey.length || commit.rkey.length > 256
      || !Number.isSafeInteger(event.time_us)) return false;
    const eventAt = Math.floor(event.time_us / 1000);
    if (eventAt < now() - WINDOW || eventAt > now() + 300000) return false;
    cursor = Math.max(cursor ?? event.time_us, event.time_us);
    const id = createHash("sha256").update(`${event.did}/${commit.rkey}`).digest("hex");
    prune();
    const previous = records.get(id);
    if (commit.operation === "delete") {
      if (!previous || event.time_us < previous.eventUs) return false;
      records.set(id, { at: eventAt, eventUs: event.time_us, deleted: true, tickers: [], label: null });
      return true;
    }
    if (commit.operation !== "create" && commit.operation !== "update") return false;
    if (previous && (commit.operation === "create" || event.time_us <= previous.eventUs || previous.deleted)) return false;
    const record = commit.record;
    if (!record || typeof record.text !== "string" || !record.text.length || record.text.length > 10000
      || typeof record.createdAt !== "string") return false;
    const at = Date.parse(record.createdAt);
    if (!Number.isFinite(at) || at < now() - WINDOW || at > now() + 300000) return false;
    const found = matching(record.text);
    if (!found.length) {
      if (previous) records.set(id, { at: eventAt, eventUs: event.time_us, deleted: true, tickers: [], label: null });
      return false;
    }
    if (queue.length >= maxQueue) { dropped++; return false; }
    const aggregate = { at, eventUs: event.time_us, tickers: found, label: null };
    records.set(id, aggregate);
    queue.push({ id, record: aggregate, text: record.text.slice(0, 3000) });
    void drain();
    return true;
  }

  function connect() {
    if (!running) return;
    const url = new URL("wss://jetstream2.us-east.bsky.network/subscribe");
    url.searchParams.set("wantedCollections", "app.bsky.feed.post");
    if (cursor) url.searchParams.set("cursor", String(cursor));
    let current;
    const retry = () => {
      if (socket !== current) return;
      connected = false; socket = undefined;
      clearTimeout(connectTimer); clearInterval(idleTimer);
      try { current?.close(); } catch { /* Socket already closed. */ }
      if (running) {
        reconnectTimer = setTimeout(connect, Math.min(30000, reconnectDelayMs * 2 ** Math.min(reconnects++, 5)));
        reconnectTimer.unref?.();
      }
    };
    try {
      current = socket = webSocketFactory(url.toString());
      current.addEventListener("open", () => {
        if (socket !== current || !running) return;
        connected = true; reconnects = 0; clearTimeout(connectTimer);
        // A half-open connection (a NAT timeout, a stalled relay) sends no close or error: the firehose is never
        // quiet for long, so a silent socket is dead and is replaced.
        lastMessageAt = now();
        clearInterval(idleTimer);
        idleTimer = setInterval(() => {
          if (socket === current && now() - lastMessageAt > idleTimeoutMs) retry();
        }, Math.min(30000, idleTimeoutMs));
        idleTimer.unref?.();
      });
      current.addEventListener("message", (event) => {
        if (socket !== current || !running) return;
        lastMessageAt = now();
        ingest(event.data);
      });
      current.addEventListener("close", retry);
      current.addEventListener("error", retry);
      connectTimer = setTimeout(retry, 15000);
      connectTimer.unref?.();
    } catch {
      current = socket;
      retry();
    }
  }

  function start() {
    if (!enabled) return Promise.resolve();
    if (running) return startPromise;
    running = true;
    const epoch = ++generation;
    modelStatus = "loading"; failures = 0;
    startPromise = (async () => {
      try {
        classifier ??= await load(cacheDir);
        if (!running || epoch !== generation) return;
        modelStatus = "ready";
        connect();
      } catch {
        markError(epoch);
      }
    })();
    return startPromise;
  }

  function stop() {
    running = false; generation++; connected = false;
    clearTimeout(reconnectTimer); clearTimeout(connectTimer); clearInterval(idleTimer); clearTimeout(recoveryTimer); recoveryTimer = undefined;
    const current = socket; socket = undefined;
    try { current?.close(); } catch { /* Socket already closed. */ }
    for (const item of queue.splice(0)) {
      item.text = "";
      if (records.get(item.id) === item.record) records.delete(item.id);
    }
  }

  // client: who selected the ticker. One client keeps at most MAX_SELECTED_PER_CLIENT tickers on the stream, so a
  // run of requests for new symbols replaces that client's own oldest picks, not everyone else's.
  function snapshot(ticker, client = "unknown") {
    prune();
    if (enabled && SYMBOL.test(ticker) && !tickers.has(ticker)) {
      selectedTickers.delete(ticker);
      const mine = [...selectedTickers].filter(([, s]) => s.client === client);
      if (mine.length >= MAX_SELECTED_PER_CLIENT) selectedTickers.delete(mine[0][0]);
      selectedTickers.set(ticker, { at: now(), client });
      if (selectedTickers.size > 64) selectedTickers.delete(selectedTickers.keys().next().value);
    }
    const counts = { positive: 0, negative: 0, neutral: 0 };
    let irony = 0;
    let last = null;
    for (const record of records.values()) if (record.label && record.tickers.includes(ticker)) {
      counts[record.label]++;
      if (record.irony) irony++;
      last = Math.max(last ?? record.at, record.at);
    }
    return {
      ticker, enabled, model: MODEL, modelName: MODEL_NAME, ironyModel: IRONY_MODEL.name, irony, modelStatus, streamConnected: connected,
      asOf: new Date(now()).toISOString(), windowMinutes: 60, ...counts,
      total: counts.positive + counts.negative + counts.neutral,
      lastPostAt: last === null ? null : new Date(last).toISOString(), dropped,
    };
  }

  return { start, stop, snapshot, ingest, classify, analyze };
}
