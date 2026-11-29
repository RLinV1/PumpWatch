import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";

const root = new URL("..", import.meta.url);
const read = (p) => readFileSync(new URL(p, root), "utf8");
const dashboard = JSON.parse(read("deploy/observability/grafana/dashboards/pumpwatch-health.json"));
const alerts = read("deploy/observability/alerts.yml");

function exported() {
  const names = new Set();
  for (const base of ["pipeline/src/main/java", "connectors/src/main/java"]) {
    const dir = new URL(`${base}/`, root);
    for (const file of readdirSync(dir, { recursive: true })) {
      if (!file.endsWith(".java")) continue;
      const src = readFileSync(new URL(file, dir), "utf8");
      for (const [, kind, raw] of src.matchAll(/(Counter|Timer|Gauge)\.builder\("([a-z0-9_.]+)"/g)) {
        const name = raw.replaceAll(".", "_");
        if (kind === "Counter") names.add(`${name}_total`);
        else if (kind === "Gauge") names.add(name);
        else for (const s of ["_seconds_bucket", "_seconds_count", "_seconds_sum", "_seconds_max"]) names.add(`${name}${s}`);
      }
    }
  }
  return names;
}

function detector(panels) {
  const start = panels.findIndex((p) => p.type === "row" && p.title === "Detector");
  if (start < 0) return [];
  const rest = panels.slice(start + 1);
  const end = rest.findIndex((p) => p.type === "row");
  return end < 0 ? rest : rest.slice(0, end);
}

const exprs = (panels) => panels.flatMap((p) => (p.targets ?? []).map((t) => t.expr));

test("detector row has the five panels in order", () => {
  assert.deepEqual(
    detector(dashboard.panels).map((p) => p.title),
    [
      "Flag latency p95 (target 60 s)",
      "Scorer windows per second",
      "Late records per second by topic",
      "Connector dead letters (last 10 min)",
      "Connector last fetch age",
    ],
  );
});

test("every pumpwatch metric used is registered by the Java code", () => {
  const known = exported();
  const used = [...exprs(dashboard.panels), alerts].flatMap((s) => s.match(/\bpumpwatch_[a-z0-9_]+/g) ?? []);
  assert.ok(used.length > 0);
  for (const name of used) assert.ok(known.has(name), `${name} is not registered in Java`);
});

test("detector queries aggregate and use no variables", () => {
  const found = exprs(detector(dashboard.panels));
  assert.equal(found.length, 7);
  for (const e of found) {
    assert.match(e, /\b(sum|max) by \(/);
    assert.doesNotMatch(e, /by \([^)]*\b(job|instance|service)\b/);
    assert.ok(!e.includes("$"), `${e} uses a variable`);
  }
});

test("panel ids are unique and panels do not overlap", () => {
  const ids = dashboard.panels.map((p) => p.id);
  assert.equal(new Set(ids).size, ids.length);
  const g = dashboard.panels.map((p) => p.gridPos);
  for (let i = 0; i < g.length; i++)
    for (let j = i + 1; j < g.length; j++) {
      const a = g[i], b = g[j];
      const apart = a.x + a.w <= b.x || b.x + b.w <= a.x || a.y + a.h <= b.y || b.y + b.h <= a.y;
      assert.ok(apart, `panels ${ids[i]} and ${ids[j]} overlap`);
    }
});

test("alerts.yml defines the detector alerts", () => {
  for (const name of ["FlagLatencyHigh", "ScorerDropping", "ConnectorDeadLetters", "ConnectorStalled"])
    assert.ok(alerts.includes(`- alert: ${name}`), name);
});
