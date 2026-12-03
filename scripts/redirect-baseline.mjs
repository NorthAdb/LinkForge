import assert from 'node:assert/strict';
import { performance } from 'node:perf_hooks';

const [action, code, method, requested = '1500', parallelism = '10'] = process.argv.slice(2);
const base = process.env.BASE_URL ?? 'http://app:8080';
const location = 'https://example.com/redirect-baseline';

const loadTargets = [base, process.env.BASE_URL_B].filter(Boolean);
const hikariMetrics = [
  'hikaricp_connections_acquire_seconds_count',
  'hikaricp_connections_acquire_seconds_sum',
  'hikaricp_connections_pending'
];
const measuredMetrics = new Set([
  ...hikariMetrics,
  'linkforge_singleflight_loads_total',
  'linkforge_singleflight_shared_total',
  'linkforge_singleflight_timeout_total'
]);

async function measureEndpoints() {
  return Promise.all(loadTargets.map(async target => {
    const response = await fetch(target + '/actuator/prometheus', {
      headers: { authorization: 'Bearer ' + process.env.LINKFORGE_BOOTSTRAP_PASSWORD },
      signal: AbortSignal.timeout(5_000)
    });
    assert.equal(response.status, 200, 'metric scrape: ' + target);
    const metrics = {};
    for (const line of (await response.text()).split('\n')) {
      const match = line.match(/^([^ {]+)(?:\{[^}]*\})?\s+(\S+)$/);
      if (match && measuredMetrics.has(match[1])) {
        metrics[match[1]] = (metrics[match[1]] ?? 0) + Number(match[2]);
      }
    }
    for (const required of hikariMetrics) {
      assert(Number.isFinite(metrics[required]), 'missing Hikari sample: ' + required);
    }
    return metrics;
  }));
}


async function api(path, data, token, idempotencyKey) {
  const headers = token ? { authorization: `Bearer ${token}` } : {};
  if (data) headers['content-type'] = 'application/json';
  if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey;
  const response = await fetch(base + path, {
    method: data ? 'POST' : 'GET',
    headers,
    body: data && JSON.stringify(data),
    signal: AbortSignal.timeout(10_000)
  });
  assert.equal(response.status, 200, path);
  const envelope = await response.json();
  return envelope.data;
}

async function login() {
  const data = await api('/api/auth/login', {
    tenantName: 'demo', username: 'admin', password: process.env.LINKFORGE_BOOTSTRAP_PASSWORD
  });
  assert.ok(data.token);
  return data.token;
}

if (action === 'create') {
  const link = await api('/api/links', { originalUrl: location }, await login());
  assert.ok(link.code);
  console.log(link.code);
} else if (action === 'login') {
  console.log(await login());
} else if (action === 'create-idempotent') {
  const token = process.env.LINKFORGE_FIXTURE_TOKEN;
  assert.ok(token, 'authenticate before starting the Redis outage');
  const link = await api('/api/links', { originalUrl: 'https://example.com/prod-idempotency' },
    token, 'prod-idempotency');
  assert.ok(link.code);
  console.log(JSON.stringify(link));
} else if (action === 'create-variants') {
  const variants = ['A', 'a'].map((key, index) => ({
    key, url: `https://example.com/variant-${index}`, weight: 1
  }));
  const link = await api('/api/links', { originalUrl: location, variants }, await login());
  assert.ok(link.code);
  console.log(link.code);
} else if (action === 'variant-report') {
  const report = await api(`/api/links/${code}/stats/ab-report?days=1`, null, await login());
  const observed = Object.fromEntries(report.variants.map(row => [row.key, row.observed]));
  assert.deepEqual(observed, { A: 2, a: 3 });
  assert.equal(report.totalClicks, 5);
  console.log(`A/B report ${JSON.stringify(observed)} total=${report.totalClicks}`);
} else if (action === 'report') {
  const report = await api(`/api/links/${code}/stats?days=1`, null, await login());
  assert.equal(report.totalClicks, Number(method));
  console.log(`report totalClicks=${report.totalClicks}`);
} else if (action === 'alert') {
  const response = await fetch(base + '/api/v1/alerts', { signal: AbortSignal.timeout(5_000) });
  assert.equal(response.status, 200);
  const { alerts } = (await response.json()).data;
  const found = alerts.find(alert => alert.labels.alertname === code && alert.state === 'firing');
  if (!found) process.exit(1);
  console.log(JSON.stringify(found));
} else if (action === 'scrape') {
  const response = await fetch(base + '/actuator/prometheus', {
    headers: { authorization: `Bearer ${process.env.LINKFORGE_BOOTSTRAP_PASSWORD}` },
    signal: AbortSignal.timeout(10_000)
  });
  assert.equal(response.status, 200);
  console.log((await response.text()).split('\n')
    .filter(line => line.startsWith(code ?? 'linkforge_outbox_sent_total')).join('\n'));
} else {
  assert.equal(action, 'load');
  assert.ok(['GET', 'HEAD'].includes(method));
  const total = Number(requested);
  const concurrency = Number(parallelism);
  assert.ok(Number.isSafeInteger(total) && total > 0);
  assert.ok(Number.isSafeInteger(concurrency) && concurrency > 0);
  const samples = [];
  const errors = {};
  let issued = 0;
  const measuring = process.env.MEASURE_POOL === '1';
  const poolBefore = measuring ? await measureEndpoints() : [];
  let poolPendingPeaks = poolBefore.map(row => row.hikaricp_connections_pending);
  let sampleInProgress;
  let sampleError;
  const sampler = measuring ? setInterval(() => {
    if (sampleInProgress) return;
    sampleInProgress = measureEndpoints().then(rows => {
      poolPendingPeaks = rows.map((row, index) =>
        Math.max(poolPendingPeaks[index], row.hikaricp_connections_pending));
    }).catch(error => { sampleError = error; }).finally(() => { sampleInProgress = undefined; });
  }, 100) : undefined;
  const start = performance.now();
  await Promise.all(Array.from({ length: concurrency }, async () => {
    while (issued < total) {
      const target = loadTargets[issued++ % loadTargets.length];
      const before = performance.now();
      try {
        const response = await fetch(`${target}/r/${code}`, {
          method, redirect: 'manual', signal: AbortSignal.timeout(10_000)
        });
        await response.arrayBuffer();
        const result = response.status !== 302 ? String(response.status)
          : response.headers.get('location') !== location ? 'wrong Location' : null;
        if (result) errors[result] = (errors[result] ?? 0) + 1;
        else samples.push(performance.now() - before);
      } catch (error) {
        errors[error.name] = (errors[error.name] ?? 0) + 1;
      }
    }
  }));
  const elapsedMs = performance.now() - start;
  clearInterval(sampler);
  await sampleInProgress;
  if (sampleError) throw sampleError;
  const poolAfter = measuring ? await measureEndpoints() : [];
  const pool = poolAfter.map((row, index) => {
    const delta = metric => (row[metric] ?? 0) - (poolBefore[index][metric] ?? 0);
    const acquisitions = delta('hikaricp_connections_acquire_seconds_count');
    const acquisitionMs = 1000 * delta('hikaricp_connections_acquire_seconds_sum');
    return {
      acquisitions, acquisitionMs: Number(acquisitionMs.toFixed(3)),
      meanAcquireMs: acquisitions ? Number((acquisitionMs / acquisitions).toFixed(3)) : null,
      pendingPeakSampled: Math.max(poolPendingPeaks[index], row.hikaricp_connections_pending),
      singleflightLoads: delta('linkforge_singleflight_loads_total'),
      singleflightShared: delta('linkforge_singleflight_shared_total'),
      singleflightTimeouts: delta('linkforge_singleflight_timeout_total')
    };
  });
  samples.sort((a, b) => a - b);
  const percentile = p => samples[Math.ceil(samples.length * p) - 1]?.toFixed(2);
  console.log(JSON.stringify({
    method, total, concurrency, valid: samples.length, errors,
    elapsedMs: elapsedMs.toFixed(2), p95Ms: percentile(0.95), p99Ms: percentile(0.99),
    validPerSecond: (samples.length * 1_000 / elapsedMs).toFixed(2),
    ...(measuring && { pool })
  }));
  assert.equal(samples.length, total);
}
