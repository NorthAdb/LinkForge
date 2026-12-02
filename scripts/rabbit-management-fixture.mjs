import assert from 'node:assert/strict';

const [action, value] = process.argv.slice(2);
const password = process.env.LINKFORGE_BOOTSTRAP_PASSWORD;
assert(password, 'missing broker fixture credentials');
const management = 'http://rabbit:15672/api';
const exchange = 'linkforge.click.exchange';
const key = 'click.recorded';
const mainQueue = 'linkforge.click.queue';

async function request(method, path, body) {
  const response = await fetch(management + path, {
    method, signal: AbortSignal.timeout(5_000),
    headers: {
      Authorization: 'Basic ' + Buffer.from('linkforge:' + password).toString('base64'),
      'Content-Type': 'application/json'
    },
    body: body && JSON.stringify(body)
  });
  const text = await response.text();
  assert(response.ok, method + ' ' + path + ' HTTP ' + response.status + ' ' + text);
  return text && JSON.parse(text);
}

const bindings = queue => '/bindings/%2F/e/' + exchange + '/q/' + encodeURIComponent(queue);
if (action === 'publish') {
  const result = await request('POST', '/exchanges/%2F/' + exchange + '/publish', {
    properties: { content_type: 'application/json', delivery_mode: 2 },
    routing_key: key, payload: value, payload_encoding: 'string'
  });
  assert.equal(result.routed, true, 'fixture replay must route to a queue');
} else if (action === 'unbind') {
  const bound = (await request('GET', bindings(mainQueue))).filter(binding => binding.routing_key === key);
  assert.equal(bound.length, 1, 'one click binding must exist before the interruption');
  await request('DELETE', bindings(mainQueue) + '/' + encodeURIComponent(bound[0].properties_key));
} else if (action === 'bind') {
  await request('POST', bindings(value || mainQueue), { routing_key: key, arguments: {} });
} else if (action === 'observation-queue') {
  await request('PUT', '/queues/%2F/' + encodeURIComponent(value), {
    durable: true, auto_delete: false, arguments: { 'x-queue-type': 'classic' }
  });
} else {
  assert.fail('unknown fixture action ' + action);
}
