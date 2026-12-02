import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { mkdir, readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';

const baseURL = process.env.BROWSER_BASE_URL;
const password = process.env.LINKFORGE_BOOTSTRAP_PASSWORD;
const dependencies = process.env.BROWSER_DEPENDENCIES;
assert(baseURL && password && dependencies, 'browser fixture environment is incomplete');
const { chromium } = createRequire(resolve(dependencies, 'package.json'))('playwright');
const browser = await chromium.launch();
const page = await browser.newPage({ baseURL, viewport: { width: 1280, height: 900 } });
page.setDefaultTimeout(15_000);
const pageErrors = [];
page.on('pageerror', error => {
  pageErrors.push(error.message);
  console.error('Browser page error:', error.message);
});
const code = 'springpreview';
const detailPath = '/api/links/' + code;
const targetServer = createServer((request, response) => {
  response.writeHead(request.url === '/spring-default' ? 200 : 404, { 'Content-Type': 'text/plain' });
  response.end('fixture destination');
}).listen(0, '127.0.0.1');
await once(targetServer, 'listening');
const defaultLocation = 'http://127.0.0.1:' + targetServer.address().port + '/spring-default';
const previewPath = detailPath + '/preview';
const early = '2026-12-08T01:00:00+08:00';
const late = '2026-12-08T03:00:00+08:00';

async function textContains(selector, fragment) {
  await page.waitForFunction(([target, text]) => document.querySelector(target)?.textContent.includes(text),
    [selector, fragment]);
}

async function signIn(consolePage) {
  await consolePage.goto('/');
  await consolePage.locator('#tenant').fill('demo');
  await consolePage.locator('#user').fill('admin');
  await consolePage.locator('#pass').fill(password);
  const response = consolePage.waitForResponse(resp =>
    new URL(resp.url()).pathname === '/api/auth/login' && resp.request().method() === 'POST');
  await consolePage.getByRole('button', { name: '登录', exact: true }).click();
  const login = await response;
  assert.equal(login.status(), 200);
  await consolePage.locator('#mainCard').waitFor();
  return { Authorization: 'Bearer ' + (await login.json()).data.token };
}

async function verifyDownload(consolePage, button, suffix, path) {
  const captured = consolePage.waitForEvent('download');
  await button.click();
  const download = await captured;
  assert.equal(await download.failure(), null);
  assert(download.suggestedFilename().endsWith(suffix));
  await download.saveAs(path);
}

async function visit() {
  const response = await page.request.get('/r/' + code, {
    maxRedirects: 0,
    headers: { 'User-Agent': 'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36' }
  });
  assert.equal(response.status(), 302);
  return response.headers().location;
}

async function preview(at) {
  await page.locator('#previewAt').fill(at);
  await page.getByRole('button', { name: '预览规则', exact: true }).click();
}

try {
  const headers = await signIn(page);

  await page.locator('#url').fill(defaultLocation);
  await page.locator('#customCode').fill(code);
  await page.getByRole('button', { name: '创建', exact: true }).click();
  await textContains('#createMsg', code);
  assert.equal(await visit(), defaultLocation);
  await page.locator('#rows tr').filter({ hasText: code }).getByRole('button', { name: '详情' }).click();
  await textContains('#dInfo', 'spring-default');
  await page.locator('#editToggleBtn').click();

  const edit = page.locator('#dEditWrap');
  for (const [key, weight, rule] of [
    ['A', '1', { devices: ['mobile'], timeWindows: [{ from: '23:00', to: '02:00', tz: 'Asia/Shanghai', weekdays: [1] }] }],
    ['B', '3', { devices: ['mobile'] }]
  ]) {
    await edit.getByRole('button', { name: '+ 加一行', exact: true }).click();
    const row = edit.locator('.v-row').last();
    await row.locator('.v-key').fill(key);
    await row.locator('.v-url').fill('https://example.com/spring-' + key);
    await row.locator('.v-weight').fill(weight);
    await row.locator('.v-rule').fill(JSON.stringify(rule));
  }

  await preview(early);
  await textContains('#previewResult', '25.00%');
  await textContains('#previewResult', '75.00%');
  console.log('PASS draft overnight A:B = 1:3');

  let release;
  let arrived;
  const gate = new Promise(resolve => { release = resolve; });
  const intercepted = new Promise(resolve => { arrived = resolve; });
  await page.route('**' + previewPath, async route => {
    if (route.request().postDataJSON().at === early) {
      const response = await route.fetch();
      arrived();
      await gate;
      await route.fulfill({ response });
    } else {
      await route.continue();
    }
  });
  try {
    await preview(early);
    await Promise.race([intercepted, page.waitForTimeout(15_000).then(() => {
      throw new Error('delayed preview did not reach the fixture');
    })]);
    await preview(late);
    await textContains('#previewResult', '100.00%');
    const delivered = page.waitForResponse(response => response.url().endsWith(previewPath)
      && response.request().postDataJSON().at === early);
    release();
    await (await delivered).finished();
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert.match(await page.locator('#previewResult').innerText(), /spring-B.*100\.00%/);
    assert.doesNotMatch(await page.locator('#previewResult').innerText(), /spring-A/);
    console.log('PASS delayed response cannot overwrite the latest preview');
  } finally {
    release();
    await page.unroute('**' + previewPath);
  }

  await page.getByRole('button', { name: '保存修改（PATCH）', exact: true }).click();
  await textContains('#editMsg', '已保存');
  await page.locator('#previewSource').selectOption('published');
  await page.locator('#previewVersion').fill('2');
  await preview(early);
  await textContains('#previewResult', '版本 2');
  await textContains('#previewResult', '75.00%');
  const publishedLocation = await visit();
  assert.match(publishedLocation, /^https:\/\/example\.com\/spring-[AB]$/);
  const publishedVariant = publishedLocation.at(-1);
  console.log('PASS real PATCH and published preview v2');

  const secondOperator = await browser.newPage({ baseURL });
  try {
    await signIn(secondOperator);
    const disabled = secondOperator.waitForResponse(response => response.url().endsWith(detailPath + '/disable'));
    await secondOperator.locator('#rows tr').filter({ hasText: code })
      .getByRole('button', { name: '禁用', exact: true }).click();
    assert.equal((await disabled).status(), 200);
  } finally {
    await secondOperator.close();
  }
  await edit.locator('.v-weight').first().fill('2');
  await page.getByRole('button', { name: '保存修改（PATCH）', exact: true }).click();
  await textContains('#editMsg', '短链已更新到版本 3');
  await page.locator('#refreshEditVersion').click();
  await textContains('#editMsg', '已刷新版本');
  await textContains('#dPills', '禁用');
  assert.equal(await edit.locator('.v-weight').first().inputValue(), '1');
  assert.equal((await page.request.get('/r/' + code, { maxRedirects: 0 })).status(), 404);
  console.log('PASS concurrent disable gives conflict, refresh preserves committed rules, visitor gets 404');

  await mkdir('target/browser', { recursive: true });
  await page.screenshot({ path: 'target/browser/route-console.png', fullPage: true });

  await page.locator('#detailOverlay').getByRole('button', { name: '关闭', exact: true }).click();
  const linkRow = page.locator('#rows tr').filter({ hasText: code });
  await linkRow.getByRole('button', { name: '启用', exact: true }).click();
  await linkRow.getByRole('button', { name: '禁用', exact: true }).waitFor();
  await linkRow.getByRole('button', { name: '详情' }).click();
  await textContains('#dPills', '启用');
  await page.locator('#editToggleBtn').click();
  await edit.getByRole('button', { name: '读取历史版本', exact: true }).click();
  await page.locator('#rollbackVersion').selectOption('1');
  await page.locator('#rollbackButton').click();
  await textContains('#editMsg', '已从 v1 回滚为 v5');
  await textContains('#dPills', '启用');
  assert.equal(await visit(), defaultLocation);
  console.log('PASS explicit enable v4 and rollback v1 target as v5');

  const reportPath = detailPath + '/stats/versions?days=30';
  const expectedRows = [
    ['v1', '单目标', '1'],
    ['v2', publishedVariant, '1'],
    ['v5', '单目标', '1']
  ];
  const deadline = Date.now() + 10_000;
  while (true) {
    const response = await page.request.get(reportPath, { headers });
    assert.equal(response.status(), 200);
    const report = (await response.json()).data;
    const breakdown = await page.request.get(detailPath + '/stats/breakdown?dim=device&days=30', { headers });
    assert.equal(breakdown.status(), 200);
    const buckets = (await breakdown.json()).data;
    const aggregateClicks = buckets.reduce((sum, bucket) => sum + Number(bucket.clicks), 0);
    if (Number(report.totalClicks) === 3 && aggregateClicks === 3) break;
    assert(Date.now() < deadline, 'expected three persisted and aggregated clicks, got '
      + report.totalClicks + ' and ' + aggregateClicks);
    await new Promise(resolve => setTimeout(resolve, 200));
  }
  await page.locator('#daysSel').selectOption('30');
  await page.getByRole('button', { name: '刷新统计和明细', exact: true }).click();
  await page.waitForFunction(() => document.querySelector('#clicksBody tbody')?.rows.length === 3);
  const rows = page.locator('#versionClickReport tbody tr');
  await rows.first().waitFor();
  const observedRows = await rows.evaluateAll(items => items.map(row => Array.from(row.cells, cell => cell.textContent)));
  assert.deepEqual(observedRows.sort(), expectedRows);
  await page.locator('#versionClickReport').evaluate(report => report.scrollIntoView({ block: 'center' }));
  await page.screenshot({ path: 'target/browser/route-version-report.png' });
  console.log('PASS console report v1, v2/' + publishedVariant + ' and v5 each contain one visit');
  await page.waitForFunction(() => {
    const image = document.querySelector('#qrImg');
    return image.complete && image.naturalWidth > 0;
  });
  await verifyDownload(page, page.getByRole('button', { name: '下载 PNG', exact: true }),
    '.png', 'target/browser/downloaded-qr.png');
  await page.locator('#shareTtl').fill('120');
  await page.getByRole('button', { name: '获取分享链', exact: true }).click();
  const share = page.locator('#shareOnce .secret-text');
  await share.waitFor();
  const shareUrl = new URL(await share.innerText());
  const shareResponse = await page.request.get(shareUrl.pathname + shareUrl.search, { maxRedirects: 0 });
  assert.equal(shareResponse.status(), 200);
  assert.match(shareResponse.headers()['content-type'], /^image\/png/);

  await page.locator('#detailOverlay').getByRole('button', { name: '关闭', exact: true }).click();
  await verifyDownload(page, page.getByRole('button', { name: '导出 CSV', exact: true }),
    '.csv', 'target/browser/downloaded-links.csv');
  assert((await readFile('target/browser/downloaded-links.csv', 'utf8')).includes(code));
  await page.locator('#filterKeyword').fill(code);
  await linkRow.getByRole('button', { name: '设密码', exact: true }).click();
  await page.locator('#pwInput').fill('fixture-gate-123');
  await page.locator('#pwOverlay').getByRole('button', { name: '提交', exact: true }).click();
  await textContains('#listMsg', '已设置访问密码');

  const visitor = await browser.newPage({ baseURL });
  try {
    const gate = await visitor.goto('/r/' + code);
    assert.equal(gate.status(), 200);
    const unlock = visitor.getByRole('button', { name: /解锁/ });
    const gateInput = visitor.locator('input[name=password]');
    await gateInput.fill('fixture-wrong');
    const denied = visitor.waitForResponse(response =>
      response.url().endsWith('/r/' + code + '/unlock') && response.request().method() === 'POST');
    await unlock.click();
    assert.equal((await denied).status(), 401);
    await visitor.getByText('密码错误 / Wrong password', { exact: true }).waitFor();
    await gateInput.fill('fixture-gate-123');
    const allowed = visitor.waitForResponse(response =>
      response.url().endsWith('/r/' + code + '/unlock') && response.request().method() === 'POST');
    const redirected = visitor.waitForResponse(response => response.url().endsWith('/r/' + code)
      && response.request().method() === 'GET' && response.status() === 302);
    await unlock.click();
    assert.equal((await allowed).status(), 200);
    assert.equal((await redirected).headers().location, defaultLocation);
    await visitor.waitForURL(defaultLocation);
    await visitor.getByText('fixture destination', { exact: true }).waitFor();
  } finally {
    await visitor.close();
  }
  await linkRow.getByRole('button', { name: '清密码', exact: true }).click();
  await page.getByRole('button', { name: '确认清除', exact: true }).click();
  await textContains('#listMsg', '已清除访问密码');
  assert.equal(await visit(), defaultLocation);
  console.log('PASS browser downloads, share image and visitor password workflow');

  page.once('dialog', dialog => dialog.accept());
  const deleted = page.waitForResponse(response =>
    response.url().endsWith(detailPath) && response.request().method() === 'DELETE');
  await linkRow.getByRole('button', { name: '删除', exact: true }).click();
  assert.equal((await deleted).status(), 200);
  await linkRow.waitFor({ state: 'detached' });
  assert.equal((await page.request.get('/r/' + code, { maxRedirects: 0 })).status(), 404);
  await page.getByRole('button', { name: '退出', exact: true }).click();
  await page.locator('#authCard').waitFor();
  console.log('PASS delete and sign out');
  assert.deepEqual(pageErrors, []);
} catch (error) {
  await mkdir('target/browser', { recursive: true });
  await page.screenshot({ path: 'target/browser/route-console-failure.png', fullPage: true });
  throw error;
} finally {
  await browser.close();
  targetServer.close();
}
