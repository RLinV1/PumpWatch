const PROMETHEUS = process.env.PROMETHEUS_URL ?? "http://127.0.0.1:9090";
const GRAFANA = process.env.GRAFANA_URL ?? "http://127.0.0.1:3001";
const LOG_SERVICES = ["proxy", "web", "api"];
const DETECTOR_METRICS = [
  "pumpwatch_flag_latency_seconds_bucket",
  "pumpwatch_scorer_scored_total",
  "pumpwatch_scorer_dropped_total",
  "pumpwatch_scorer_stale_total",
  "pumpwatch_late_records_total",
];
const DETECTOR_ALERTS = ["FlagLatencyHigh", "ScorerDropping", "ConnectorDeadLetters", "ConnectorStalled"];
const TIMEOUT_MS = Number(process.env.CHECK_TIMEOUT_MS ?? 180_000);

async function getJson(url) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new Error(`${url} timed out`)), 10_000);
  try {
    const res = await fetch(url, { signal: controller.signal });
    if (!res.ok) throw new Error(`${url} answered ${res.status}`);
    return await res.json();
  } finally {
    clearTimeout(timer);
  }
}

async function problems() {
  const found = [];
  const targets = await getJson(`${PROMETHEUS}/api/v1/targets?state=active`);
  for (const t of targets.data.activeTargets) {
    if (t.health !== "up") found.push(`target ${t.labels.job}/${t.labels.instance} is ${t.health}: ${t.lastError}`);
  }
  if (targets.data.activeTargets.length === 0) found.push("Prometheus has no active targets");

  const probes = await getJson(`${PROMETHEUS}/api/v1/query?query=${encodeURIComponent("probe_success")}`);
  if (probes.data.result.length === 0) found.push("no probe results yet");
  for (const p of probes.data.result) {
    if (p.value[1] !== "1") found.push(`probe ${p.metric.instance} failed`);
  }

  const labels = await getJson(`${GRAFANA}/api/datasources/proxy/uid/loki/loki/api/v1/label/service/values`);
  const services = labels.data ?? [];
  for (const s of LOG_SERVICES) {
    if (!services.includes(s)) found.push(`Loki has no logs for ${s} (has: ${services.join(", ") || "none"})`);
  }

  const names = new Set((await getJson(`${PROMETHEUS}/api/v1/label/__name__/values`)).data);
  for (const m of DETECTOR_METRICS) {
    if (!names.has(m)) found.push(`Prometheus has no ${m}`);
  }

  const rules = await getJson(`${PROMETHEUS}/api/v1/rules?type=alert`);
  const ruleNames = new Set(rules.data.groups.flatMap((g) => g.rules.map((r) => r.name)));
  for (const a of DETECTOR_ALERTS) {
    if (!ruleNames.has(a)) found.push(`Prometheus has no alert rule ${a}`);
  }

  const board = await getJson(`${GRAFANA}/api/dashboards/uid/pumpwatch-health`);
  const panels = board.dashboard.panels;
  const row = panels.findIndex((p) => p.type === "row" && p.title === "Detector");
  if (row < 0) {
    found.push("dashboard has no Detector row");
  } else {
    const rest = panels.slice(row + 1);
    const next = rest.findIndex((p) => p.type === "row");
    for (const panel of next < 0 ? rest : rest.slice(0, next)) {
      for (const t of panel.targets ?? []) {
        try {
          await getJson(`${PROMETHEUS}/api/v1/query?query=${encodeURIComponent(t.expr)}`);
        } catch (error) {
          found.push(`panel "${panel.title}" query failed: ${error.message}`);
        }
      }
    }
  }
  return found;
}

const deadline = Date.now() + TIMEOUT_MS;
let last = [];
for (;;) {
  try {
    last = await problems();
  } catch (error) {
    last = [error.cause?.code ?? error.message];
  }
  if (last.length === 0) {
    console.log("observability ok: targets up, probes passing, logs flowing, dashboard and detector checks present");
    process.exit(0);
  }
  if (Date.now() > deadline) break;
  await new Promise((resolve) => setTimeout(resolve, 10_000));
}
console.error(`observability check failed:\n- ${last.join("\n- ")}`);
process.exit(1);
