import assert from "node:assert/strict";
import { test } from "node:test";
import { createNewsSentimentLoader } from "../news-sentiment.mjs";

const news = { ticker: "GME", asOf: "2026-11-06T12:00:00Z", items: [{ id: "1", title: "Synthetic profits grew", url: "https://example.com", source: "mock", symbols: ["GME"] }] };

test("news uses the financial-news classifier, coalesces requests and keeps source fields", async () => {
  let calls = 0;
  const load = createNewsSentimentLoader({ loadNews: async () => news, enabled: true, loadClassifier: async () => async (text) => {
    calls++; assert.equal(text, news.items[0].title); return [{ label: "positive", score: 0.9 }];
  } });
  const [a, b] = await Promise.all([load("GME"), load("GME")]);
  assert.deepEqual(a, b);
  assert.equal(calls, 1);
  assert.equal(a.items[0].sentiment, "positive");
  assert.equal(a.sentimentModel, "Financial DistilRoBERTa");
  assert.equal(a.items[0].url, news.items[0].url);
  await load("GME");
  assert.equal(calls, 1);
});

test("disabled news sentiment does not load a model", async () => {
  const load = createNewsSentimentLoader({ loadNews: async () => news, enabled: false, loadClassifier: () => { throw new Error("must not load"); } });
  assert.deepEqual(await load("GME"), news);
});

test("inference errors preserve the headlines and report unavailable sentiment", async () => {
  for (const classifier of [async () => { throw new Error("private model path"); }, async () => [{ label: "wrong" }]]) {
    const load = createNewsSentimentLoader({ loadNews: async () => news, enabled: true, loadClassifier: async () => classifier });
    const result = await load("GME");
    assert.deepEqual(result.items, news.items);
    assert.equal(result.sentimentStatus, "error");
    assert.ok(!JSON.stringify(result).includes("private"));
  }
});


test("a transient failure retries the same snapshot after the backoff and then caches success", async () => {
  let loads = 0, clock = 0;
  const load = createNewsSentimentLoader({ loadNews: async () => news, enabled: true, now: () => clock, retryMs: 1000, loadClassifier: async () => {
    loads++;
    return async () => { if (loads === 1) throw new Error("transient failure"); return [{ label: "positive" }]; };
  } });
  assert.equal((await load("GME")).sentimentStatus, "error");
  assert.equal((await load("GME")).sentimentStatus, "error"); // inside the backoff: no new load
  assert.equal(loads, 1);
  clock = 1000;
  const [a, b] = await Promise.all([load("GME"), load("GME")]);
  assert.equal(a.sentimentStatus, "ready");
  assert.equal(b.items[0].sentiment, "positive");
  await load("GME");
  assert.equal(loads, 2);
});

test("a headline that never finishes times out instead of holding the queue", async () => {
  let loads = 0;
  const load = createNewsSentimentLoader({ loadNews: async () => news, enabled: true, inferenceTimeoutMs: 20, retryMs: 0,
    loadClassifier: async () => { loads++; return loads === 1 ? () => new Promise(() => {}) : async () => [{ label: "positive" }]; } });
  assert.equal((await load("GME")).sentimentStatus, "error");
  assert.equal((await load("GME")).sentimentStatus, "ready");
});

test("a slow model sends the headlines by the deadline and labels them for the next poll", async () => {
  let release;
  const load = createNewsSentimentLoader({ loadNews: async () => news, enabled: true, responseDeadlineMs: 20,
    loadClassifier: () => new Promise((resolve) => { release = () => resolve(async () => [{ label: "negative" }]); }) });
  const first = await load("GME");
  assert.equal(first.sentimentStatus, "busy");
  assert.equal(first.items[0].title, news.items[0].title);
  assert.equal(first.items[0].sentiment, undefined);
  release();
  await new Promise((r) => setTimeout(r, 10));
  const next = await load("GME");
  assert.equal(next.sentimentStatus, "ready");
  assert.equal(next.items[0].sentiment, "negative");
});

test("a timed-out headline never runs beside the next one", async () => {
  let running = 0, most = 0, release;
  const many = { ...news, items: [1, 2, 3].map((n) => ({ ...news.items[0], id: String(n), title: `Headline ${n}` })) };
  const load = createNewsSentimentLoader({ loadNews: async () => many, enabled: true, inferenceTimeoutMs: 20, retryMs: 0, responseDeadlineMs: 1000,
    loadClassifier: async () => async () => {
      running++; most = Math.max(most, running);
      await new Promise((resolve) => { release = resolve; setTimeout(resolve, 60); });
      running--;
      return [{ label: "positive" }];
    } });
  assert.equal((await load("GME")).sentimentStatus, "error");
  release?.();
  await new Promise((resolve) => setTimeout(resolve, 80));
  assert.equal(most, 1);
});
