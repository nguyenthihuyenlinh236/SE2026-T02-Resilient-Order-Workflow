import test from 'node:test';
import assert from 'node:assert/strict';
import { interactiveSession } from './interactive-session.mjs';

function fixture(q) {
  const cart = {
    store: 'Cửa hàng STORE-001',
    sku: 'SKU SKU-001',
    quantity: String(q),
    unitPrice: '100,00 VND',
    total: `Tổng tham khảo: ${q * 100},00 VND`,
    consent: true
  };

  const request = {
    key: `key-${q}`,
    trace: `trace-${q}`,
    payload: JSON.stringify({
      storeId: 'STORE-001',
      items: [{ sku: 'SKU-001', quantity: q }],
      paymentMethod: 'MOCK_BALANCE',
      paymentConsent: true
    })
  };

  const admission = {
    orderId: `ORD-12345678-abcd-abcd-abcd-123456789ab${q}`,
    correlationId: request.trace,
    status: 'PENDING',
    createdAt: '2026-12-23T12:00:00Z'
  };

  const confirmed = {
    ...admission,
    status: 'CONFIRMED',
    totalAmount: `${q * 100}.00`,
    currency: 'VND'
  };

  return { cart, request, admission, confirmed };
}

function complete(s, q) {
  const f = fixture(q);
  s.begin(f.cart);
  s.submit(f.request);
  s.admit(202, f.admission);
  s.observe(f.admission);
  return s.observe(f.confirmed);
}

test('three sequential orders in one session', () => {
  const s = interactiveSession();
  for (const q of [1, 2, 3]) {
    assert.equal(complete(s, q).cart.quantity, q);
    assert.equal(s.active(), undefined);
  }
  assert.equal(s.history().length, 3);
  assert.equal(new Set(s.history().map(x => x.orderId)).size, 3);
  assert.deepEqual(s.history().map(x => x.cart.amount),
    ['100.00', '200.00', '300.00']);
});

test('reject concurrent checkout', () => {
  const s = interactiveSession();
  s.begin(fixture(1).cart);
  assert.throws(() => s.begin(fixture(2).cart));
});

test('reject quantity mismatch', () => {
  const s = interactiveSession();
  s.begin(fixture(1).cart);
  assert.throws(() => s.submit(fixture(3).request));
});

test('reject duplicate checkout key', () => {
  const s = interactiveSession();
  complete(s, 1);
  const f = fixture(2);
  s.begin(f.cart);
  assert.throws(() => s.submit({ ...f.request, key: 'key-1' }));
});

test('reject wrong order identity', () => {
  const s = interactiveSession();
  const f = fixture(1);
  s.begin(f.cart);
  s.submit(f.request);
  s.admit(202, f.admission);
  assert.throws(() => s.observe(fixture(2).confirmed));
});

test('reject incorrect total', () => {
  const s = interactiveSession();
  const f = fixture(1);
  s.begin(f.cart);
  s.submit(f.request);
  s.admit(202, f.admission);
  assert.throws(() =>
    s.observe({ ...f.confirmed, totalAmount: '999.00' }));
});

test('reject non-202 admission', () => {
  const s = interactiveSession();
  const f = fixture(1);
  s.begin(f.cart);
  s.submit(f.request);
  assert.throws(() => s.admit(200, f.admission));
});
