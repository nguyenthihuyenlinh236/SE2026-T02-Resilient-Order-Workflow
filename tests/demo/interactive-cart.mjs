import assert from 'node:assert/strict';

export function readCart() {
  const cards = document.querySelectorAll('.grid article.card');
  const summary = document.querySelector('aside.summary');
  const consent = document.querySelector('#consent');

  if (cards.length !== 1 || !summary || !consent) {
    throw new Error('Unexpected cart structure');
  }

  const card = cards[0];
  const text = node => node?.textContent.trim();

  return {
    store: text(summary.querySelector('p')),
    sku: text(card.querySelector('p')),
    quantity: card.querySelector('.controls input')?.value,
    unitPrice: text(card.querySelector('.price')),
    total: text(summary.querySelector('h2')),
    consent: consent.checked && !consent.disabled
  };
}

export function validateCart(cart) {
  assert.equal(cart.store, 'Cửa hàng STORE-001');
  assert.equal(cart.sku, 'SKU SKU-001');
  assert.equal(cart.consent, true);
  assert.equal(typeof cart.quantity, 'string');
  assert.match(cart.quantity, /^[0-9]+$/);

  const quantity = Number(cart.quantity);
  assert.ok(Number.isSafeInteger(quantity)
    && quantity >= 1 && quantity <= 2147483647);

  const unit = /^100(?:,0{1,2})? VND$/;
  assert.match(cart.unitPrice, unit);

  const amount = BigInt(quantity) * 100n;
  const formatted = new Intl.NumberFormat('vi-VN').format(amount);

  assert.ok(['', ',0', ',00'].some(suffix =>
    cart.total === `Tổng tham khảo: ${formatted}${suffix} VND`));

  return {
    storeId: 'STORE-001',
    sku: 'SKU-001',
    quantity,
    amount: `${amount}.00`
  };
}
