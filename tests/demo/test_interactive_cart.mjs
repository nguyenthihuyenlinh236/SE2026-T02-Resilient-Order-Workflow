import test from 'node:test';
import assert from 'node:assert/strict';
import { validateCart } from './interactive-cart.mjs';

function cart(q, total) {
  return {
    store: 'Cửa hàng STORE-001',
    sku: 'SKU SKU-001',
    quantity: String(q),
    unitPrice: '100,00 VND',
    total: `Tổng tham khảo: ${total},00 VND`,
    consent: true
  };
}

for (const [q, total] of [[1, '100'], [2, '200'], [3, '300'], [10, '1.000']]) {
  test(`cart quantity ${q}`, () => {
    const actual = validateCart(cart(q, total));
    assert.equal(actual.quantity, q);
    assert.equal(actual.amount, `${q * 100}.00`);
  });
}

for (const q of ['0', '-1', '1.5', '', '2147483648', 'abc']) {
  test(`reject invalid quantity ${q}`, () => {
    assert.throws(() => validateCart(cart(q, '200')));
  });
}

for (const [field, value] of [
  ['consent', false],
  ['sku', 'SKU SKU-002'],
  ['store', 'Cửa hàng STORE-002'],
  ['unitPrice', '90,00 VND'],
  ['total', 'Tổng tham khảo: 300,00 VND']
]) {
  test(`reject incorrect ${field}`, () => {
    assert.throws(() => validateCart({
      ...cart(2, '200'), [field]: value
    }));
  });
}
