import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const [command, value, argument] = process.argv.slice(2);
const code = 'springaudit';
const path = '/api/links/' + code;
const base = 'http://app:8080';
const cases = [
  { version: 1, variant: 'A', marker: 'lf-audit-one' },
  { version: 2, variant: 'A', marker: 'lf-audit-two' },
  { version: 3, variant: 'a', marker: 'lf-audit-three' }
];
const defaultUrl = 'https://example.com/reconcile-default';
const target = step => 'https://example.com/reconcile-v' + step.version;

async function api(method, path, data, token) {
  const response = await fetch(base + path, {
    method, redirect: 'manual', signal: AbortSignal.timeout(10_000),
    headers: {
      ...(token && { Authorization: 'Bearer ' + token }),
      ...(data && { 'Content-Type': 'application/json' })
    },
    body: data && JSON.stringify(data)
  });
  assert.equal(response.status, 200, method + ' ' + path);
  return (await response.json()).data;
}

if (command === 'manifest') {
  const rows = readFileSync(value, 'utf8').trim().split(/\r?\n/).map(line => JSON.parse(line));
  assert.equal(rows.length, cases.length);
  const events = cases.map(expected => {
    const found = rows.find(row => row.marker === expected.marker);
    assert(found && /^[A-Za-z0-9-]+$/.test(found.eventId), 'missing event for ' + expected.marker);
    assert.equal(found.day, argument, 'fixture window changed during capture');
    return { eventId: found.eventId, version: expected.version, variant: expected.variant, webhookStatus: 'PENDING' };
  });
  console.log(JSON.stringify({ tenantId: rows[0].tenantId, linkId: rows[0].linkId, day: argument, events }, null, 2));
} else if (command === 'click') {
  const selected = value === 'loss' ? { ...cases[2], marker: 'lf-audit-loss' } : cases[Number(value) - 1];
  assert(selected, 'unknown fixture click');
  const response = await fetch(base + '/r/' + code, {
    redirect: 'manual', headers: { 'User-Agent': selected.marker }, signal: AbortSignal.timeout(10_000)
  });
  assert.equal(response.status, 302);
  assert.equal(response.headers.get('location'), target(selected));
  console.log(selected.marker + ' returned 302 ' + target(selected));
} else {
  const { token } = await api('POST', '/api/auth/login', {
    tenantName: 'demo', username: 'admin', password: process.env.LINKFORGE_BOOTSTRAP_PASSWORD
  });
  if (command === 'setup') {
    await api('PUT', '/api/webhooks/endpoint', { url: 'http://127.0.0.1:8081/fixture', enabled: true }, token);
    const link = await api('POST', '/api/links', {
      customCode: code, originalUrl: defaultUrl,
      variants: [{ key: cases[0].variant, url: target(cases[0]), weight: 1 }]
    }, token);
    assert.equal(link.code, code);
  } else if (command === 'publish') {
    const step = cases[Number(value) - 1];
    assert(step && step.version > 1);
    const link = await api('PATCH', path, {
      expectedVersion: step.version - 1,
      variants: [{ key: step.variant, url: target(step), weight: 1 }]
    }, token);
    assert.equal(link.version, step.version);
  } else {
    assert.fail('unknown fixture command ' + command);
  }
}
