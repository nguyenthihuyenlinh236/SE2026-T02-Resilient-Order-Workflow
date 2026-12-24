import { interactiveSession } from './interactive-session.mjs';
import { acceptCheckout } from './interactive-browser.mjs';
import assert from 'node:assert/strict';
import { setTimeout as delay } from 'node:timers/promises';

// Command replies bypass the Network queue, including replies needed by its first event.
export function connect(child, observe, fail, timeout = 5000) {
  const waiting = new Map();
  let sequence = 0, remainder = '', closed = false;
  function close() {
    if (closed) return;
    closed = true;
    for (const reject of waiting.values()) reject({});
    fail(Error('CDP disconnected'));
  }
  child.once('exit', close).once('error', close);
  child.stdio[3].on('error', close);
  child.stdio[4].on('error', close).once('end', close).setEncoding('utf8').on('data', chunk => {
    const parts = (remainder + chunk).split('\0');
    remainder = parts.pop();
    try {
      for (const part of parts) {
        if (closed) return;
        const msg = JSON.parse(part);
        if (msg.id) waiting.get(msg.id)?.(msg);
        else observe(msg);
      }
    } catch { close(); }
  });
  function command(method, params = {}, sessionId) {
    return new Promise((resolve, reject) => {
      if (closed) return reject(Error('CDP closed'));
      const id = ++sequence;
      const timer = setTimeout(() => waiting.get(id)?.({}), timeout);
      waiting.set(id, msg => {
        clearTimeout(timer);
        waiting.delete(id);
        if (msg.error || !msg.result) reject(Error('CDP command failed'));
        else resolve(msg.result);
      });
      child.stdio[3].write(JSON.stringify({ id, method, params, sessionId }) + '\0');
    });
  }
  return { command, close };
}

export async function picture(tab, save, orderId, status, current, key) {
  const visible = async () => {
    const { result } = await tab('Runtime.evaluate', {
      expression: '[document.querySelector("#screen")?.innerText, document.body.innerText,'
        + ' !!document.querySelector("input[type=password]")]',
      returnByValue: true,
    });
    const [screen, page, password] = result.value;
    if (password || (key && page.includes(key))) throw Error('Unsafe capture');
    const words = screen?.split(/[^A-Za-z0-9_-]+/) ?? [];
    return words.includes(orderId) && words.includes(status)
      && !words.includes(status === 'PENDING' ? 'CONFIRMED' : 'PENDING');
  };
  for (let i = 0; i < 40 && current(); i++) {
    if (await visible() && current()) {
      try {
        const shot = await tab('Page.captureScreenshot');
        if (!current() || !await visible() || !current()) return false;
        save(status + '.png', Buffer.from(shot.data, 'base64'));
        return true;
      } catch { return false; }
    }
    await delay(100);
  }
  if (current()) throw Error('Order not rendered');
  return false;
}

const orders = '/api/v1/orders';
const login = '/api/v1/auth/login';
const me = '/api/v1/auth/me';
const expected = { storeId: 'STORE-001', items: [{ sku: 'SKU-001', quantity: 2 }],
  paymentMethod: 'MOCK_BALANCE', paymentConsent: true };

export function observer({ origin, tab, record, admit, capture, loggedIn, outcome, expectedQuantity = 2,
    interactive = false, takeCart, orderLimit = 3, panel = null }) {
  assert.ok(Number.isInteger(expectedQuantity)
    && expectedQuantity >= 1 && expectedQuantity <= 2147483647);
  const expectedCart = {
    ...expected,
    items: [{ ...expected.items[0], quantity: expectedQuantity }],
  };
  if (interactive) {
    assert.equal(typeof takeCart, 'function');
    assert.ok(Number.isInteger(orderLimit)
      && orderLimit >= 1 && orderLimit <= 3);
  }

  const multi = interactive ? interactiveSession() : null;
  let completedOrders = 0;

  const requests = new Map(), finished = new Set(), earlyReads = [];
  let queue = Promise.resolve(), authenticated = false, customer = false, post, admission;
  let pending, finalCapture, confirmed = false, closed = false;
  async function bodyOf(requestId) {
    const data = await tab('Network.getResponseBody', { requestId });
    return JSON.parse(data.base64Encoded ? Buffer.from(data.body, 'base64').toString() : data.body);
  }
  function read(req, body) {
    assert.ok(req.url === origin + orders + '/' + admission.orderId
      && body.orderId === admission.orderId && body.correlationId === admission.correlationId);
    if (body.status === 'PENDING') return;
    assert.ok(body.status === 'CONFIRMED');
    if (confirmed) return;
    if (multi) multi.observe(body);
    confirmed = true;
    finalCapture = complete(body).catch(() => {
      closed = true;
      outcome.reject(Error('Order not rendered'));
    });
  }
  async function complete(body) {
    const shot = await capture(body.orderId, 'CONFIRMED', () => !closed, post.ipc.key);
    const pendingShot = await pending;
    if (closed) return;
    if (multi) {
      assert.ok(pendingShot && shot, 'Missing interactive screenshot');
    }

    record('GET/UI CONFIRMED', { orderId: body.orderId, createdAt: admission.createdAt,
      pendingShot, confirmedShot: shot });

    if (multi) {
      completedOrders++;

      if (completedOrders < orderLimit) {
        post = undefined;
        admission = undefined;
        pending = undefined;
        confirmed = false;
        earlyReads.length = 0;

        record('READY FOR NEXT ORDER', {
          completedOrders,
          orderId: body.orderId
        });

        return;
      }
    }

    closed = true;
    outcome.resolve();
  }
  async function event({ method, params: p }) {
    if (closed) return;
    if (method === 'Fetch.requestPaused' && panel) {
      assert.ok(multi && p.request.url === origin + orders && p.request.method === 'POST');
      const req = requests.get(p.networkId);
      assert.ok(req && req === post && !req.paused);
      req.paused = true;
      if (req.armed && !req.lost) {
        req.lost = await panel.drop(p, req, completedOrders + 1);
      } else {
        await tab('Fetch.continueRequest', { requestId: p.requestId });
      }
      return;
    }
    const id = p.requestId;
    if (method === 'Network.requestWillBeSent') {
      const { url, method: verb, headers, postData } = p.request;
      const path = new URL(url).pathname;
      assert.ok(!requests.has(id));
      if (path === '/api/v1/auth/logout') throw Error('Session ended');
      if (![login, me, orders].includes(path) && !path.startsWith(orders + '/')) return;
      if (path === me && !authenticated) return; // initial anonymous session probe
      assert.ok(!p.redirectResponse && url === origin + path && !finished.has(id));
      const req = { path, url };
      if (path === login) {
        assert.ok(!authenticated && verb === 'POST');
      } else if (path === orders) {
        if (multi && confirmed && finalCapture) {
          await finalCapture;
          if (closed) return;
        }
        const retry = !!(panel && multi && post?.retryReady);
        assert.ok(customer && (!post || retry) && verb === 'POST');
        const values = new Headers(headers);
        const key = values.get('idempotency-key'), trace = values.get('x-correlation-id');
        assert.ok(key && /^[!-~]{1,512}$/.test(key) && trace && /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(trace));
        req.ipc = { key, trace, payload: postData };

        if (retry) {
          assert.equal(key, post.ipc.key);
          assert.equal(trace, post.ipc.trace);
          assert.equal(postData, post.ipc.payload);
          req.ipc = post.ipc;
          req.lost = post.lost;
          req.retried = true;
        } else if (multi) {
          assert.ok(completedOrders < orderLimit);
          const snapshot = await takeCart();
          const cart = acceptCheckout(multi, snapshot, req.ipc);
          req.ipc.observedQuantity = cart.quantity;
          req.ipc.observedAmount = cart.amount;
          if (panel) req.armed = await panel.take();
        } else {
          assert.deepEqual(JSON.parse(postData), expectedCart);
        }
        post = req;
      } else {
        assert.ok(verb === 'GET' && (path === me || (customer && post?.status === 202)));
      }
      requests.set(id, req);
    }
    const req = requests.get(id);
    if (method === 'Network.responseReceived') {
      const { url, status, fromDiskCache, fromServiceWorker } = p.response;
      if (authenticated && url.startsWith(origin + '/api/') && [401, 403].includes(status)) {
        const endpoint = new URL(url).pathname;
        const category =
          endpoint === '/api/v1/catalog/items' ? 'CATALOG' :
          endpoint === me ? 'ME' :
          endpoint === orders ? 'CREATE' : 'OTHER';

        throw Error('SESSION_' + category + '_' + status);
      }
      if (!req) return;
      assert.ok(url === req.url && !fromDiskCache && !fromServiceWorker);
      assert.ok(status === (req.path === login ? 204 : req === post ? 202 : 200));
      if (req.status) return;
      req.status = status;
      if (req.path === login) {
        assert.ok(!authenticated);
        authenticated = true;
        loggedIn();
      }
    }
    if (!req) return;
    // Chromium may abort the empty login body after delivering HTTP 204.
    // The subsequent authenticated /me must still establish CUSTOMER before Create.
    if (method === 'Network.loadingFailed' && panel && req === post && req.armed && req.lost
        && !req.retried && p.errorText === 'net::ERR_FAILED') {
      requests.delete(id);
      finished.add(id);
      await panel.lost(req, completedOrders + 1);
      req.retryReady = true;
      return;
    }
    if (method === 'Network.loadingFailed') {
      if (req.path !== login || req.status !== 204 || p.errorText !== 'net::ERR_ABORTED') {
        throw Error('Network failure');
      }
    } else if (method !== 'Network.loadingFinished') return;
    assert.ok(req.status);
    requests.delete(id);
    finished.add(id);
    if (req.path === login) return;
    const body = await bodyOf(id);
    if (closed) return;
    if (req.path === me) {
      assert.ok(body.principalId === 'forward-fixture-owner');
      assert.deepEqual(body.roles, ['CUSTOMER']);
      if (!customer && panel) await panel.start();
      if (!customer) record('CUSTOMER');
      customer = true;
    } else if (req === post) {
      assert.ok(body.status === 'PENDING' && body.correlationId === req.ipc.trace
        && /^ORD-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(body.orderId)
        && Number.isFinite(Date.parse(body.createdAt)));
      if (panel) {
        assert.ok(req.paused && !req.armed);
        if (req.retried) assert.deepEqual(body, req.lost);
        await panel.pending(req,body,completedOrders + 1);
      }
      admission = body;

      if (multi) multi.admit(req.status, body);

      admit({ ...req.ipc, status: req.status, admission });
      record('PENDING', { orderId: body.orderId, createdAt: body.createdAt });
      pending = capture(body.orderId, 'PENDING', () => !closed && !confirmed, req.ipc.key).catch(() => false);
      for (const pair of earlyReads) {
        if (!closed) read(...pair);
      }
    } else if (!admission) {
      earlyReads.push([req, body]); // GET finished after POST headers but before POST loadingFinished
    } else read(req, body);
  }
  return {
    accept(msg) {
      if (msg.method.startsWith('Network.') || (panel && msg.method === 'Fetch.requestPaused')) {
        queue = queue.then(() => event(msg)).catch(error => {
          closed = true;

          const known = [
            'Session ended',
            'Network failure',
            'Missing or ambiguous cart context',
            'Missing or ambiguous cart observation',
            'Cart snapshot failed',
            'CDP command failed'
          ];

          const reason = known.includes(error?.message)
            || /^SESSION_(CATALOG|ME|CREATE|OTHER)_(401|403)$/.test(error?.message)
            ? error.message
            : 'CHECKOUT_ASSERTION';

          const location = String(error?.stack ?? '')
            .match(/observer\.mjs:(\d+):\d+/);

          outcome.reject(Error(
            reason + '_L' + (location?.[1] ?? 'unknown')
          ));
        });
      }
      return queue;
    },
    async stop() {
      closed = true;
      await queue;
      await Promise.all([pending, finalCapture]);
    },
  };
}
