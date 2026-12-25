import test from 'node:test';
import assert from 'node:assert/strict';
import { createCart, quantity, total } from '../src/cart.js';

const item = { sku: 'A', name: 'Cà phê', unitPrice: '12000.25', availableForOrder: true };

test('quantity rejects invalid input, fractions and overflow', () => {
  for (const value of ['', '-1', '0', '1.5', '1e2', '2147483648', ' 2 ']) {
    assert.throws(() => quantity(value), RangeError);
  }
  assert.equal(quantity('2147483647'), 2147483647);
});

test('cart is scoped by store and calculates display-only decimal totals', () => {
  const cart = createCart();
  cart.add('one', item, '2');
  cart.add('one', item, '1');
  assert.equal(total(cart.list('one')), '36000.75');
  assert.deepEqual(cart.list('other'), []);
  cart.reconcile('one', []);
  assert.equal(cart.list('one')[0].availableForOrder, false);
  cart.remove('one', item.sku);
  assert.equal(total(cart.list('one')), '0');
});

test('unavailable items and overflowing additions leave cart unchanged', () => {
  const cart = createCart();
  assert.throws(() => cart.add('one', { ...item, availableForOrder: false }, 1), RangeError);
  cart.add('one', item, '2147483647');
  assert.throws(() => cart.add('one', item, 1), RangeError);
  assert.equal(cart.list('one')[0].quantity, 2147483647);
});
