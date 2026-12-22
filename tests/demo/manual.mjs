// Local presenter only. Observe Chromium over private pipes, never drive form inputs.
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { get } from 'node:https';
import { createServer } from 'node:net';
import { resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';

const dir = process.env.ROW_RUN;
const privateLogin = resolve(dir, 'login.json');
const save = (file, data) => {
  const path = resolve(dir, file);
  writeFileSync(path + '.tmp', data, { mode: 0o600 });
  renameSync(path + '.tmp', path);
};
let stage = 'TLS';
let browser, server, origin;
const record = (phase, data = {}) => {
  stage = phase;
  save('screen.json', JSON.stringify({ phase, origin, time: Date.now(), ...data }));
};
const tool = (name, ...args) => execFileSync(name, args, { stdio: 'ignore', timeout: 10000 });

async function frontend() {
  tool('openssl', 'x509', '-inform', 'DER', '-in', 'order.der', '-out', 'order.pem');
  tool('openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
    '-subj', '/CN=localhost', '-addext', 'subjectAltName=IP:127.0.0.1',
    '-keyout', 'frontend.key', '-out', 'frontend.pem');
  for (const db of ['.pki/nssdb', '.local/share/pki/nssdb']) {
    mkdirSync(db, { recursive: true });
    tool('certutil', '-N', '-d', 'sql:' + db, '--empty-password');
    tool('certutil', '-A', '-d', 'sql:' + db, '-n', 'checkout', '-t', 'P,,', '-i', 'frontend.pem');
  }
  const socket = createServer().listen(0, '127.0.0.1');
  await once(socket, 'listening');
  origin = 'https://127.0.0.1:' + socket.address().port;
  socket.close();
  await once(socket, 'close');
  const script = fileURLToPath(new URL('../../frontend/scripts/server.mjs', import.meta.url));
  server = spawn(process.execPath, [script], {
    env: { FRONTEND_MODE: 'real', FRONTEND_ORIGIN: origin, ORDER_UPSTREAM: process.env.ORDER_UPSTREAM,
      FRONTEND_TLS_KEY: resolve('frontend.key'), FRONTEND_TLS_CERT: resolve('frontend.pem'),
      ORDER_CA_FILE: resolve('order.pem') }, stdio: 'ignore',
  });
  record('HTTPS');
  save('frontend.pem', readFileSync('frontend.pem'));
  for (let i = 0; i < 30 && server.exitCode === null; i++) {
    const ready = await new Promise(done => {
      get(origin, { ca: readFileSync('frontend.pem'), timeout: 1000 }, r => {
        r.resume();
        done(r.statusCode === 200);
      }).on('error', () => done(false)).on('timeout', function () { this.destroy(); });
    });
    if (ready) return;
    await delay(100);
  }
  throw Error('frontend unavailable');
}

// No debugging port. Only observe the freshly opened, isolated tab.
function connect(child, observe) {
  const waiting = new Map();
  let remainder = '';
  child.stdio[4].setEncoding('utf8').on('data', chunk => {
    const parts = (remainder + chunk).split('\0');
    remainder = parts.pop();
    for (const part of parts) {
      const msg = JSON.parse(part);
      if (msg.id) {
        waiting.get(msg.id)?.(msg);
        waiting.delete(msg.id);
      } else observe(msg);
    }
  });
  return async (method, params = {}, sessionId) => {
    const id = ++sequence;
    const reply = new Promise(done => waiting.set(id, done));
    child.stdio[3].write(JSON.stringify({ id, method, params, sessionId }) + '\0');
    const msg = await reply;
    assert.ok(!msg.error);
    return msg.result;
  };
}
let sequence = 0;

async function present(credentials, probe = false) {
  record('CHROMIUM');
  browser = spawn('/usr/bin/chromium', [...(probe ? ['--headless'] : []), '--remote-debugging-pipe', '--no-first-run',
    '--disable-background-networking', '--disable-sync', '--disable-default-apps',
    '--user-data-dir=' + resolve('profile'), 'about:blank'],
  { stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe'] });
  const outcome = Promise.withResolvers();
  const exit = () => outcome.reject(Error('Chromium exited'));
  browser.once('exit', exit);
  const requests = new Map();
  let session, admission, pending, login = false;
  const command = connect(browser, msg => {
    if (session && msg.sessionId === session) observe(msg.method, msg.params).catch(outcome.reject);
  });
  const tab = (method, params) => command(method, params, session);
  async function picture(status) {
    for (let i = 0; i < 40; i++) {
      const { result } = await tab('Runtime.evaluate', {
        expression: 'document.querySelector("#screen")?.innerText', returnByValue: true,
      });
      if (result.value?.includes(admission.orderId) && result.value.includes(status)) {
        const shot = await tab('Page.captureScreenshot');
        save(status + '.png', Buffer.from(shot.data, 'base64'));
        return;
      }
      await delay(100);
    }
    throw Error('Order not rendered');
  }
  async function observe(method, p) {
    if (method === 'Network.requestWillBeSent') {
      const { url, headers, postData } = p.request;
      if (url === origin + '/api/v1/orders' && p.request.method === 'POST') {
        const values = new Headers(headers);
        requests.set(p.requestId, { key: values.get('idempotency-key'),
          trace: values.get('x-correlation-id'), payload: postData });
      }
    }
    if (method === 'Network.responseReceived') {
      const { url, status } = p.response;
      if (url === origin + '/api/v1/auth/login' && status === 204) {
        login = true;
        rmSync(privateLogin, { force: true });
        record('CUSTOMER');
      }
      if (admission && url === origin + '/api/v1/orders/' + admission.orderId && status === 200) {
        requests.set(p.requestId, { read: true });
      }
      const req = requests.get(p.requestId);
      if (req) req.status = status;
    }
    if (method !== 'Network.loadingFinished') return;
    const request = requests.get(p.requestId);
    if (!request) return;
    requests.delete(p.requestId);
    const data = await tab('Network.getResponseBody', { requestId: p.requestId });
    const body = JSON.parse(data.base64Encoded ? Buffer.from(data.body, 'base64').toString() : data.body);
    if (!request.read) {
      assert.ok(login && !admission && request.key && request.trace && request.status === 202);
      assert.equal(body.status, 'PENDING');
      assert.equal(body.correlationId, request.trace);
      assert.deepEqual(JSON.parse(request.payload), { storeId: 'STORE-001', items: [{ sku: 'SKU-001', quantity: 2 }],
        paymentMethod: 'MOCK_BALANCE', paymentConsent: true });
      admission = body;
      // #249 reads this one line over stdin/stdout, never store the idempotency key.
      process.stdout.write(JSON.stringify({ ...request, admission }) + '\n');
      await picture('PENDING');
      pending = true;
      record('PENDING', { orderId: body.orderId, createdAt: body.createdAt });
    } else if (body.status === 'CONFIRMED') {
      assert.ok(pending && admission.orderId === body.orderId && body.correlationId === admission.correlationId);
      await picture('CONFIRMED');
      record('GET/UI CONFIRMED', { orderId: body.orderId, createdAt: admission.createdAt });
      outcome.resolve();
    }
  }
  async function open() {
    const { targetId } = await command('Target.createTarget', { url: 'about:blank' });
    session = (await command('Target.attachToTarget', { targetId, flatten: true })).sessionId;
    await tab('Network.enable', { maxPostDataSize: 65536 });
    if (!probe) save('login.json', JSON.stringify(credentials));
    const navigation = await tab('Page.navigate', { url: origin });
    assert.ok(!navigation.errorText);
    if (probe) {
      for (let i = 0; i < 40; i++) {
        const { result } = await tab('Runtime.evaluate', {
          expression: 'document.title === "Resilient Order Workflow" && !!document.querySelector("#notice")',
        });
        if (result.value) {
          record('HTTPS 200 / ORDER 502 / CHROMIUM');
          outcome.resolve();
          return;
        }
        await delay(100);
      }
      throw Error('Page not loaded');
    }
    record('LOGIN');
  }
  open().catch(outcome.reject);
  await outcome.promise;
  browser.off('exit', exit);
  if (!probe) await delay(5000);
}

try {
  process.umask(0o077);
  await frontend();
  if (process.argv[2] === '--probe') {
    const status = await new Promise((done, reject) => {
      get(origin + '/api/v1/auth/csrf', { ca: readFileSync('frontend.pem') }, r => {
        r.resume();
        done(r.statusCode);
      }).on('error', reject);
    });
    assert.equal(status, 502);
    record('HTTPS 200 / ORDER 502');
    if (process.argv[3] === '--browser') await present(null, true);
  } else {
    await present(JSON.parse(readFileSync(0, 'utf8')));
  }
} catch {
  record('FAIL: ' + stage);
  process.exitCode = 1;
} finally {
  rmSync(privateLogin, { force: true });
  browser?.kill();
  server?.kill();
}
