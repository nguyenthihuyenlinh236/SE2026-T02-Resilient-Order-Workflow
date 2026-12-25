import {recovery} from './recovery-ui.mjs';
import { panelBridge } from './order-panel.mjs';
import { openInput, watchBalance } from './balance-pipe.mjs';
import { interactiveContext } from './interactive-context.mjs';
// Local presenter only. Observe Chromium over private pipes, never drive form inputs.
import { connect, observer, picture } from './observer.mjs';
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { get } from 'node:https';
import { createServer } from 'node:net';
import { resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';

const interactive = process.argv[2] === '--interactive';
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
async function present(credentials, probe = false, input = null) {
  record('CHROMIUM');
  browser = spawn('/usr/bin/chromium', [...(probe ? ['--headless'] : []), '--remote-debugging-pipe', '--no-first-run',
    '--disable-background-networking', '--disable-sync', '--disable-default-apps',
    '--user-data-dir=' + resolve('profile'), 'about:blank'],
  { stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe'] });
  const outcome = Promise.withResolvers();
  let session, watcher, isolated;
  let round = 0;
  const { command, close } = connect(browser, msg => {
    if (session && msg.sessionId === session) {
      isolated?.accept(msg);
      wallet?.accept(msg);
      watcher?.accept(msg);
    }
  }, outcome.reject);
  const tab = (method, params) => command(method, params, session);
  if (interactive && !probe) {
    isolated = interactiveContext(tab, origin);
  }

  const wallet = input && watchBalance(tab, isolated, input, origin);
  const panel = wallet && process.argv[4] === '--unified'
    ? panelBridge(tab, isolated, save) : null;
  if (!probe) watcher = observer({
    panel,
    origin, tab, outcome,
    interactive,
    orderLimit: 3,
    takeCart: interactive ? () => isolated.takeCart() : undefined,
    record: (phase, data = {}) => {
      if (phase === 'CUSTOMER') wallet?.activate();
      if (interactive && phase === 'PENDING') round++;

      const details = interactive
        ? { ...data, round }
        : data;

      record(phase, details);

      if (interactive && phase === 'GET/UI CONFIRMED') {
        save('order-' + round + '.json', JSON.stringify({
          phase,
          round,
          orderId: data.orderId,
          createdAt: data.createdAt,
          pendingShot: data.pendingShot,
          confirmedShot: data.confirmedShot,
          time: Date.now()
        }));
      }
    },
    loggedIn: () => rmSync(privateLogin, { force: true }),
    admit: data => process.stdout.write(JSON.stringify(data) + '\n'),
    capture: async (...args) => {
      const index = round;

      const target = interactive
        ? (file, data) => save('order-' + index + '-' + file, data)
        : save;

      if (wallet) await wallet.capture(args[1]);
      if (panel && args[1] === 'CONFIRMED') await panel.confirmed(args[0], index);
      return picture(tab, target, ...args);
    },
  });
  async function open() {
    const { targetId } = await command('Target.createTarget', { url: 'about:blank' });
    session = (await command('Target.attachToTarget', { targetId, flatten: true })).sessionId;
    if (isolated) await isolated.install();

    await tab('Network.enable', { maxPostDataSize: 65536 });
    if (panel) await tab('Fetch.enable', {patterns:[
      {urlPattern: origin + '/api/v1/orders', requestStage: 'Response'}
    ]});
    if (!probe) {
      save('login.json', JSON.stringify(credentials));
      record('LOGIN');
    }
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
  }
  const deadline = setTimeout(
    () => outcome.reject(Error('Checkout timeout')),
    interactive ? 720000 : 240000
  );
  try {
    open().catch(outcome.reject);
    await outcome.promise;
    if (panel) {
      await delay(3000);
      wallet.stop();
      await tab('Fetch.disable', {});
      record('RECOVERY');
      await recovery(tab,isolated,dir,save);
    } else if (!probe) await delay(5000);
  } finally {
    clearTimeout(deadline);
    panel?.stop();
    wallet?.stop();
    close();
    await watcher?.stop();
  }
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
    if (interactive && process.argv[3] === '--show-balance') {
      const input = openInput(process.stdin, process.stdout);
      try { await present(await input.login(), false, input); }
      finally { input.close(); }
    } else {
      await present(JSON.parse(readFileSync(0, 'utf8')));
    }
  }
} catch (error) {
  const message = String(error?.message ?? '');

  const reason =
    /^(SESSION_(CATALOG|ME|CREATE|OTHER)_(401|403)|CHECKOUT_ASSERTION|Session ended|Network failure|Missing or ambiguous cart context|Missing or ambiguous cart observation|Cart snapshot failed|CDP command failed)_L(\d+|unknown)$/.test(message)
      ? message
      : ['CDP disconnected', 'CDP closed', 'Checkout timeout',
         'Order not rendered', 'Page not loaded'].includes(message)
        ? message
        : 'UNCLASSIFIED';

  record('FAIL: ' + stage, { reason });
  process.exitCode = 1;
} finally {
  rmSync(privateLogin, { force: true });
  browser?.kill();
  server?.kill();
}
