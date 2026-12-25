import assert from 'node:assert/strict';
import { validateCart } from './interactive-cart.mjs';

export function interactiveSession() {
  const orders = new Map();
  const keys = new Map();
  const traces = new Set();
  let current;

  function begin(snapshot) {
    assert.ok(!current, 'Previous checkout still active');
    const cart = validateCart(snapshot);
    current = { cart, phase: 'CART' };
  }

  function submit({ key, trace, payload }) {
    assert.equal(current?.phase, 'CART');
    assert.equal(typeof key, 'string');
    assert.equal(typeof trace, 'string');
    assert.match(key, /^[!-~]{1,512}$/);
    assert.match(trace, /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/);
    assert.ok(!keys.has(key), 'Duplicate checkout key');
    assert.ok(!traces.has(trace), 'Duplicate correlation');

    const cart = current.cart;
    assert.deepEqual(JSON.parse(payload), {
      storeId: cart.storeId,
      items: [{ sku: cart.sku, quantity: cart.quantity }],
      paymentMethod: 'MOCK_BALANCE',
      paymentConsent: true
    });

    current = { ...current, key, trace, payload, phase: 'SUBMITTED' };
    keys.set(key, trace);
    traces.add(trace);
  }

  function admit(status, body) {
    assert.equal(current?.phase, 'SUBMITTED');
    assert.equal(status, 202);
    assert.equal(body.status, 'PENDING');
    assert.equal(body.correlationId, current.trace);
    assert.match(body.orderId,
      /^ORD-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/);
    assert.ok(Number.isFinite(Date.parse(body.createdAt)));
    assert.ok(!orders.has(body.orderId), 'Duplicate order');

    current = {
      ...current,
      orderId: body.orderId,
      phase: 'PENDING'
    };
    orders.set(body.orderId, current);
    return structuredClone(current);
  }

  function observe(body) {
    assert.equal(current?.phase, 'PENDING');
    assert.equal(body.orderId, current.orderId);
    assert.equal(body.correlationId, current.trace);

    if (body.status === 'PENDING') return;

    assert.equal(body.status, 'CONFIRMED');
    assert.equal(body.totalAmount, current.cart.amount);
    assert.equal(body.currency, 'VND');

    const completed = { ...current, phase: 'CONFIRMED' };
    orders.set(current.orderId, completed);
    current = undefined;
    return structuredClone(completed);
  }

  return {
    begin, submit, admit, observe,
    active: () => structuredClone(current),
    history: () => structuredClone([...orders.values()])
  };
}
