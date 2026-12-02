import assert from 'node:assert/strict';
import { performance } from 'node:perf_hooks';

const [action, code, method, requested = '1500', parallelism = '10'] = process.argv.slice(2);
const base = process.env.BASE_URL ?? 'http://app:8080';
const location = 'https://example.com/redirect-baseline';

async function api(path, data, token) {
  const headers = token ? { authorization: `Bearer ${token}` } : {};
  if (data) headers['content-type'] = 'application/json';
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
  const start = performance.now();
  await Promise.all(Array.from({ length: concurrency }, async () => {
    while (issued < total) {
      issued++;
      const before = performance.now();
      try {
        const response = await fetch(`${base}/r/${code}`, {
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
  samples.sort((a, b) => a - b);
  const percentile = p => samples[Math.ceil(samples.length * p) - 1]?.toFixed(2);
  console.log(JSON.stringify({
    method, total, concurrency, valid: samples.length, errors,
    elapsedMs: elapsedMs.toFixed(2), p95Ms: percentile(0.95), p99Ms: percentile(0.99),
    validPerSecond: (samples.length * 1_000 / elapsedMs).toFixed(2)
  }));
  assert.equal(samples.length, total);
}
