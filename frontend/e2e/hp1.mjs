// Invoked only by the autonomous #247 test driver, in its disposable directory.
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { randomUUID } from 'node:crypto';
import { setTimeout as delay } from 'node:timers/promises';
import { resolve } from 'node:path';
import { setDefaultCACertificates } from 'node:tls';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';
import { login, checkout, confirmed } from './checkout.mjs';

const credentials = JSON.parse(readFileSync(0, 'utf8'));
const run = (tool, ...args) => execFileSync(tool, args, { stdio: 'ignore' });
run('openssl', 'x509', '-inform', 'DER', '-in', 'order.der', '-out', 'order.pem');
run('openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
  '-subj', '/CN=localhost', '-addext', 'subjectAltName=IP:127.0.0.1',
  '-keyout', 'frontend.key', '-out', 'frontend.pem');
// Playwright's API transport and Chromium must both verify the loopback certificate.
setDefaultCACertificates([readFileSync('frontend.pem', 'utf8')]);
for (const dir of ['.pki/nssdb', '.local/share/pki/nssdb']) {
  mkdirSync(dir, { recursive: true });
  run('certutil', '-N', '-d', 'sql:' + dir, '--empty-password');
  run('certutil', '-A', '-d', 'sql:' + dir, '-n', 'checkout', '-t', 'P,,', '-i', 'frontend.pem');
}
const socket = createServer().listen(0, '127.0.0.1');
await once(socket, 'listening');
const origin = 'https://127.0.0.1:' + socket.address().port;
socket.close();
await once(socket, 'close');
const server = spawn(process.execPath, [fileURLToPath(new URL('../scripts/server.mjs', import.meta.url))], {
  env: { ...process.env, FRONTEND_MODE: 'real', FRONTEND_ORIGIN: origin,
    FRONTEND_TLS_CERT: resolve('frontend.pem'), FRONTEND_TLS_KEY: resolve('frontend.key'),
    ORDER_CA_FILE: resolve('order.pem') },
  stdio: ['ignore', 'ignore', 'inherit'],
});
let browser;
let stage = 'launch';
try {
  browser = await chromium.launch({ executablePath: '/usr/bin/chromium' });
  const page = await browser.newPage();
  page.setDefaultTimeout(12000);
  const pictures = new URL('../../order-service/target/checkout61/' + randomUUID() + '/', import.meta.url);
  const capture = async name => {
    stage = name;
    await page.screenshot({ path: fileURLToPath(new URL(name + '.png', pictures)), fullPage: true });
  };
  stage = 'login';
  const auth = page.waitForResponse(r => r.url() === origin + '/api/v1/auth/login');
  await login(page, origin, credentials.username, credentials.password);
  assert.equal((await auth).status(), 204);
  const session = async () => (await page.context().cookies()).find(c => c.name === 'ROWSESSION');
  const cookie = await session();
  assert.ok(cookie?.secure && cookie.httpOnly);
  stage = 'checkout';
  // Observe one real owner read before interrupting exactly one subsequent poll.
  const initialRead = page.waitForResponse(r => r.url().startsWith(origin + '/api/v1/orders/'));
  const submission = await checkout(page, capture);
  const { orderId } = submission.admission;
  const url = origin + '/api/v1/orders/' + orderId;
  process.stdout.write(JSON.stringify(submission) + '\n');
  const initial = await initialRead;
  assert.equal(initial.url(), url);
  assert.equal(initial.status(), 200);
  assert.equal((await initial.json()).status, 'PENDING');
  await page.route(url, route => route.abort('failed'), { times: 1 });
  const resume = page.getByRole('button', { name: 'Tải lại trạng thái' });
  await resume.waitFor();
  assert.ok(!(await page.locator('#screen').innerText()).includes('CONFIRMED'));
  await capture('unavailable');
  stage = 'resume';
  const terminal = page.waitForResponse(async response => response.url() === url
    && response.status() === 200 && (await response.json()).status === 'CONFIRMED', { timeout: 180000 });
  await resume.click();
  const response = await terminal;
  const body = await response.json();
  assert.equal(body.orderId, orderId);
  assert.equal(body.correlationId, submission.trace);
  assert.equal(response.request().headers()['x-correlation-id'], submission.trace);
  assert.ok((await session())?.value === cookie.value);
  await confirmed(page, orderId, capture);
  assert.ok((await page.locator('#screen').innerText()).includes('CONFIRMED'));
  let extraReads = 0;
  page.on('request', request => { if (request.url() === url) extraReads++; });
  await delay(2500); // Longer than one coordinator polling interval.
  assert.equal(extraReads, 0);
} catch (error) {
  // Never print Playwright request headers, fixtures, or form values.
  console.error('Browser stage:', stage, error.name, error.stack.split('\n').filter(s => s.includes('e2e/')).join('\n'));
  process.exitCode = 1;
} finally {
  await browser?.close();
  server.kill();
}
