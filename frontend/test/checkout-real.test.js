import test from 'node:test';
import assert from 'node:assert/strict';
import { createSession } from '../src/auth.js';
import { matchesOrder, validAdmission } from '../src/checkout/real.js';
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
