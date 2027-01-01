import { NEWS_MODEL, loadTextClassifier, sentimentLabel } from "./text-models.mjs";
import { MODEL_CACHE_DIR } from "./bluesky-sentiment.mjs";

// After a failure the model is reloaded no sooner than retryMs later, so every visitor does not start a new load,
// and one headline that never finishes cannot hold the four pending slots until restart.
export function createNewsSentimentLoader({ loadNews, enabled = false, loadClassifier = () => loadTextClassifier(NEWS_MODEL, MODEL_CACHE_DIR),
  now = Date.now, retryMs = 60000, inferenceTimeoutMs = 10000, responseDeadlineMs = 3000 }) {
  const cache = new Map(), pending = new Map();
  let classifier, inference = Promise.resolve(), failedUntil = 0;
  const withTimeout = (work) => {
    let timer;
    return Promise.race([work, new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error("News sentiment timed out")), inferenceTimeoutMs);
    })]).finally(() => clearTimeout(timer));
  };
  // The browser gives up on a context read after 6 seconds. Headlines that are already here go out by the deadline
  // marked busy, and the labelling finishes into the cache for the next poll.
  const byDeadline = (work, data) => {
    let timer;
    return Promise.race([work, new Promise((resolve) => {
      timer = setTimeout(() => resolve({ ...data, sentimentModel: NEWS_MODEL.name, sentimentStatus: "busy" }), responseDeadlineMs);
    })]).finally(() => clearTimeout(timer));
  };
  return async function load(ticker = null, client) {
    const data = await loadNews(ticker, client);
    if (!enabled) return data;
    const key = `${ticker ?? "market"}:${data.asOf}`;
    if (cache.has(key)) return cache.get(key);
    if (pending.has(key)) return byDeadline(pending.get(key), data);
    if (now() < failedUntil) return { ...data, sentimentModel: NEWS_MODEL.name, sentimentStatus: "error" };
    if (pending.size >= 4) return { ...data, sentimentModel: NEWS_MODEL.name, sentimentStatus: "busy" };
    const work = (async () => {
      try {
        classifier ??= Promise.resolve().then(loadClassifier);
        const classify = await classifier;
        const items = [];
        for (const item of data.items) {
          // Chain on the classify call itself, not the timeout race, so a slow headline never overlaps the next one.
          const run = inference.then(() => classify(item.title));
          inference = run.catch(() => {});
          const result = [].concat(await withTimeout(run))[0];
          items.push({ ...item, sentiment: sentimentLabel(result?.label) });
        }
        return { ...data, items, sentimentModel: NEWS_MODEL.name, sentimentStatus: "ready" };
      } catch {
        classifier = undefined;
        inference = Promise.resolve(); // a hung call belongs to the discarded model; the reloaded one starts clean
        failedUntil = now() + retryMs;
        return { ...data, sentimentModel: NEWS_MODEL.name, sentimentStatus: "error" };
      }
    })().then((result) => {
      if (result.sentimentStatus === "ready") cache.set(key, result);
      if (cache.size > 31) cache.delete(cache.keys().next().value);
      return result;
    }).finally(() => pending.delete(key));
    pending.set(key, work);
    return byDeadline(work, data);
  };
}
