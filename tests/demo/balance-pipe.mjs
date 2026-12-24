import { createInterface } from 'node:readline';
import { formatBalance, renderBalance } from './demo-balance.mjs';

export function openInput(stdin, stdout) {
  const lines = createInterface({ input: stdin });
  const it = lines[Symbol.asyncIterator]();
  let ended = false;
  function close() {
    ended = true;
    lines.close();
    stdin.pause();
  }
  async function next() {
    if (ended) throw Error('Closed');
    let timer;
    try {
      const reply = await Promise.race([it.next(), new Promise((_, reject) => {
        timer = setTimeout(() => reject(Error('Timeout')), 3000);
      })]);
      if (reply.done) throw Error('EOF');
      return JSON.parse(reply.value);
    } catch {
      close();
      throw Error('Unavailable');
    } finally {
      clearTimeout(timer);
    }
  }
  return { login: next, close, read() {
    if (!ended) stdout.write('BALANCE_VERIFIED_OWNER\n');
    return next();
  } };
}

// Executed in the isolated main-frame world. Never return credentials or the principal.
async function owner() {
  const r = await fetch('/api/v1/auth/me', { credentials: 'same-origin', cache: 'no-store',
    redirect: 'error', signal: AbortSignal.timeout(2000) });
  if (r.status !== 200) return false;
  const p = await r.json();
  return p.principalId === 'forward-fixture-owner' && Array.isArray(p.roles)
    && p.roles.length === 1 && p.roles[0] === 'CUSTOMER';
}

export function watchBalance(tab, isolated, input, origin) {
  let active = false, stopped = false, pending = false, busy = false;
  let version = 0, queue = Promise.resolve(), timer, scheduled;
  const live = v => active && !stopped && v === version;
  async function evaluate(id, expression) {
    const r = await tab('Runtime.evaluate', { contextId: id, expression,
      returnByValue: true, awaitPromise: true });
    if (r.exceptionDetails) throw Error('Isolated observer failed');
    return r.result.value;
  }
  async function draw(id, value) {
    return evaluate(id, '(' + renderBalance.toString() + ')(' + JSON.stringify(value) + ')');
  }
  async function update(v) {
    if (!live(v)) return;
    const id = await isolated.contextId();
    if (!live(v)) return;
    if (pending) return draw(id, 'Đang cập nhật…');
    await draw(id, null);
    const check = '(' + owner.toString() + ')()';
    if (!live(v) || !await evaluate(id, check) || !live(v)) return;
    let text;
    try { text = formatBalance(await input.read()); }
    catch { text = 'Chưa cập nhật'; }
    if (!live(v) || !await evaluate(id, check) || !live(v)) return;
    if (await draw(id, text)) {
      clearTimeout(timer);
      // Drop an idle value instead of keeping a stale balance or renewing an idle session.
      timer = setTimeout(() => {
        if (live(v)) void draw(id, null).catch(() => {});
      }, 30000);
    }
  }
  function refresh() {
    const v = ++version;
    queue = queue.then(() => update(v)).catch(() => {});
    return queue;
  }
  function stop() {
    stopped = true;
    active = false;
    version++;
    clearInterval(scheduled);
    clearTimeout(timer);
    void isolated.contextId().then(id => draw(id, null)).catch(() => {});
  }
  async function poll() {
    if (!active || busy || pending) return;
    busy = true;
    try {
      const id = await isolated.contextId();
      const changed = await evaluate(id, `(() => {
        const button = [...document.querySelectorAll('button')].find(
          b => b.textContent.trim() === 'Đăng xuất');
        if (!button) return false;
        const cart = !!document.querySelector('aside.summary');
        const changed = window.__rowNav !== button || window.__rowCart !== cart;
        window.__rowNav = button;
        window.__rowCart = cart;
        return changed;
      })()`);
      if (changed && active && !pending) await refresh();
    } catch { /* A detached document has no panel. */ }
    finally { busy = false; }
  }
  return {
    activate() {
      if (stopped || active) return;
      active = true;
      scheduled = setInterval(poll, 500);
      void poll();
    },
    accept({ method, params }) {
      if (!active) return;
      if (method === 'Network.requestWillBeSent' &&
          params.request.url === origin + '/api/v1/auth/logout') stop();
      if (method === 'Network.responseReceived' &&
          params.response.url.startsWith(origin + '/api/') &&
          [401, 403].includes(params.response.status)) stop();
    },
    capture(status) {
      pending = status === 'PENDING';
      return refresh();
    },
    stop
  };
}
