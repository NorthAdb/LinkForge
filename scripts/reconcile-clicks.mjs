import { readFileSync } from 'node:fs';
import { join } from 'node:path';

const [manifestPath, snapshotDir] = process.argv.slice(2);
if (!manifestPath || !snapshotDir) {
  throw new Error('usage: node scripts/reconcile-clicks.mjs MANIFEST SNAPSHOT_DIR');
}
const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'));
const { tenantId, linkId, day, events } = manifest;
if (!Number.isSafeInteger(tenantId) || !Number.isSafeInteger(linkId)
    || !/^\d{4}-\d{2}-\d{2}$/.test(day) || !Array.isArray(events) || events.length === 0
    || new Set(events.map(e => e.eventId)).size !== events.length) {
  throw new Error('manifest must identify one tenant, link, day and a non-empty unique event set');
}
const columns = ['stage', 'key', 'expected', 'observed', 'difference'];
console.log(columns.join('\t'));
console.error('tenant=' + tenantId + ' link=' + linkId + ' day=' + day);
let differences = 0;

function snapshot(stage) {
  return readFileSync(join(snapshotDir, stage + '.jsonl'), 'utf8')
    .split(/\r?\n/).filter(Boolean).map(line => JSON.parse(line));
}

function countBy(rows, keyOf, countOf = () => 1) {
  const counts = new Map();
  for (const row of rows) {
    const key = JSON.stringify(keyOf(row));
    counts.set(key, (counts.get(key) ?? 0) + countOf(row));
  }
  return counts;
}

function compare(stage, expected, observed) {
  for (const key of [...new Set([...expected.keys(), ...observed.keys()])].sort()) {
    const want = expected.get(key) ?? 0;
    const got = observed.get(key) ?? 0;
    const difference = got - want;
    if (difference !== 0) differences++;
    console.log([stage, key, want, got, difference].join('\t'));
  }
}

const attribution = row => [row.eventId, row.version, row.variant];
compare('outbox', countBy(events, e => [...attribution(e), 'SENT']),
  countBy(snapshot('outbox'), e => [...attribution(e), e.status]));
compare('detail', countBy(events, attribution), countBy(snapshot('detail'), attribution));
compare('consumed', countBy(events, e => e.eventId), countBy(snapshot('consumed'), e => e.eventId));
compare('daily', countBy(events, () => day), countBy(snapshot('daily'), row => row.day, row => row.clicks));
compare('variant', countBy(events.filter(e => e.variant !== null), e => e.variant),
  countBy(snapshot('variant'), e => e.variant, e => e.clicks));
compare('webhook', countBy(events.filter(e => e.webhookStatus), e => ['evt_' + e.eventId, e.webhookStatus]),
  countBy(snapshot('webhook'), e => [e.eventId, e.status]));

console.error('differences=' + differences);
process.exitCode = differences === 0 ? 0 : 1;
