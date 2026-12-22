import test from 'node:test';
import assert from 'node:assert/strict';
import { createSession } from '../src/auth.js';
import { createRealCheckout, matchesOrder, validAdmission } from '../src/checkout/real.js';
import { accepted, checkoutFixture } from '../mock/checkout.js';

const line = { sku: 'SKU', quantity: 2 };
const context = { admission: accepted, storeId: 'SHOP', lines: [line] };
const attemptId = '00000003-0000-4000-8000-000000000003';
const terminal = {
  ...checkoutFixture.retry, status: 'CONFIRMED', storeId: 'SHOP', reservationStatus: 'COMMITTED',
  items: [{ ...line, unitPrice: '100.00', lineTotal: '200.00' }], totalAmount: '200.00',
  currentAttemptId: attemptId, canRetryPayment: false,
  attempts: [{ attemptId, status: 'SUCCEEDED', paymentId: 'PAY-1', retryable: false, reasonCode: null }],
};

test('real admission requires a pending snapshot bound to this correlation and a safe ID', () => {
  assert.ok(validAdmission(accepted, accepted.correlationId));
  for (const fields of [{ orderId: '../other' }, { orderId: 'x'.repeat(129) }, { status: 'CONFIRMED' },
    { expireAt: accepted.createdAt }, { createdAt: 'bad' }, { correlationId: 'other' }]) {
    assert.equal(validAdmission({ ...accepted, ...fields }, accepted.correlationId), false);
  }
});

test('terminal GET must match admission, items and successful current attempt', () => {
  assert.ok(matchesOrder(terminal, context));
  for (const fields of [{ orderId: 'other' }, { storeId: 'other' }, { correlationId: 'wrong' },
    { items: [] }, { attempts: [] }, { currency: 'USD' }, { currentAttemptId: null },
    { createdAt: 'bad' }, { reservationStatus: 'UNKNOWN' }, { totalAmount: 200 }, { totalAmount: '201.00' },
    { attempts: [...terminal.attempts, ...terminal.attempts] }, { consentReference: null },
    { attempts: [...terminal.attempts, { ...terminal.attempts[0], paymentId: 'PAY-2',
      attemptId: '00000004-0000-4000-8000-000000000004' }] },
    { attempts: [{ ...terminal.attempts[0], retryable: true }] },
    { obligationId: 'bad' }, { attempts: [{ ...terminal.attempts[0], status: 'UNKNOWN' }] }]) {
    assert.equal(matchesOrder({ ...terminal, ...fields }, context), false);
  }
});

test('checkout verifies CUSTOMER before sending and after receiving, aborts old session', async () => {
  const owner = { principalId: 'a', displayName: 'A', roles: ['CUSTOMER'] };
  let principal = owner;
  let calls = 0;
  const session = createSession(async route => {
    if (route.endsWith('/csrf')) return Response.json({ headerName: 'X-CSRF-TOKEN', token: 'rotated' });
    if (route.endsWith('/me')) return Response.json(principal);
    calls++;
    principal = { ...owner, principalId: 'b' };
    return Response.json(accepted, { status: 202 });
  });
  await session.bootstrap();
  const scope = session.checkout(owner);
  assert.equal(scope.csrf, 'rotated');
  const send = () => scope.request('/api/v1/orders', { method: 'POST' });
  assert.equal((await send()).status, 401);
  assert.equal((await send()).status, 401);
  principal = { ...owner, roles: ['OPERATOR'] };
  assert.equal((await send()).status, 401);
  session.clear();
  await assert.rejects(send(), { name: 'AbortError' });
  assert.equal(calls, 1);
});

test('the real session passes errors through without an automatic second POST', async () => {
  const owner = { principalId: 'a', displayName: 'A', roles: ['CUSTOMER'] };
  for (const status of [400, 401, 403, 404, 409, 503]) {
    let count = 0;
    const session = createSession(async (route, options) => {
      if (route.endsWith('/me')) return Response.json(owner);
      if (route.endsWith('/csrf')) return Response.json({ headerName: 'X-CSRF-TOKEN', token: 'rotated' });
      count++;
      assert.equal(options.credentials, 'same-origin');
      assert.equal(options.redirect, 'error');
      assert.equal(options.cache, 'no-store');
      return Response.json({ error: { code: 'TEST' } }, { status, headers: { 'X-Private': 'test' } });
    });
    await session.bootstrap();
    const scope = session.checkout(owner);
    const response = await scope.request('/api/v1/orders', { method: 'POST' });
    assert.equal(response.status, status);
    assert.equal(count, 1);
  }
});

test('lost 202 and replay conflict survive A → B → A with fenced responses and fresh CSRF', async t => {
  const nodes = [];
  const panel = { append() {}, prepend() {}, addEventListener() {}, querySelector: () => panel };
  globalThis.document = { createElement(tag) {
    const node = { tag, isConnected: true, append() {}, setAttribute() {},
      addEventListener(event, action) { this[event] = action; } };
    nodes.push(node);
    return node;
  } };
  t.after(() => { delete globalThis.document; });
  const screen = { replaceChildren() { nodes.length = 0; } };
  const buttons = () => nodes.filter(node => node.tag === 'button');
  const tick = () => new Promise(resolve => setImmediate(resolve));
  const pending = new Map();
  const orders = new Map();
  const posts = [];
  const late = Promise.withResolvers();
  let owner, token, checkout;
  const session = createSession(async (route, options) => {
    if (route.endsWith('/csrf')) return Response.json({ headerName: 'X-CSRF-TOKEN', token });
    if (route.endsWith('/me')) return Response.json(owner);
    if (options.method !== 'POST') return new Promise(() => {});
    posts.push(options);
    if (posts.length === 1) throw new Error('lost 202');
    if (posts.length === 2) return Response.json({ error: { code: 'IDEMPOTENCY_KEY_CONFLICT' } }, { status: 409 });
    if (posts.length === 3) await late.promise;
    return Response.json({ ...accepted, correlationId: options.headers['X-Correlation-Id'] }, { status: 202 });
  });
  async function login(principalId, csrf) {
    checkout?.dispose();
    session.clear();
    screen.replaceChildren();
    token = csrf;
    owner = { principalId, displayName: principalId, roles: ['CUSTOMER'] };
    await session.bootstrap();
    checkout = createRealCheckout({ ...session.checkout(owner), pending, orders, screen, enter() {}, accepted() {} });
    if (checkout.hasPending()) checkout.resume();
  }
  await login('A', 'old');
  checkout.addConsent(panel, { ...context, admission: undefined, currency: 'VND',
    lines: [{ ...line, name: 'Private A', unitPrice: '100', availableForOrder: true }] });
  const box = nodes.find(node => node.tag === 'input');
  box.checked = true;
  box.onchange();
  const send = buttons()[0];
  send.click();
  await tick();
  const original = orders.get('A');
  assert.equal(posts.length, 1);
  await buttons()[0].click();
  assert.deepEqual(buttons().map(b => b.textContent), ['Gửi lại cùng yêu cầu']);
  send.click();
  assert.equal(posts.length, 2);
  assert.equal(orders.get('A'), original);
  const stale = buttons()[0].click();
  await tick();
  await login('B', 'other');
  assert.ok(posts[2].signal.aborted);
  late.resolve();
  await stale;
  assert.equal(checkout.hasPending(), false);
  assert.equal(checkout.hasOrder(), false);
  assert.equal(nodes.length, 0);
  assert.equal(original.admission, undefined);
  await login('A', 'fresh');
  assert.equal(posts.length, 3);
  assert.ok(nodes.some(node => node.textContent?.includes('Private A')));
  await buttons()[0].click();
  assert.equal(original.admission.orderId, accepted.orderId);
  assert.equal(pending.size, 0);
  assert.deepEqual(posts.map(p => p.headers['X-CSRF-TOKEN']), ['old', 'old', 'old', 'fresh']);
  for (const post of posts) {
    assert.equal(post.headers['X-Correlation-Id'], original.trace);
    assert.equal(post.headers['Idempotency-Key'], posts[0].headers['Idempotency-Key']);
    assert.equal(post.body, posts[0].body);
  }
  checkout.dispose();
});
