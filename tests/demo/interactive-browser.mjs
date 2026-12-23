import assert from 'node:assert/strict';
import { readCart, validateCart } from './interactive-cart.mjs';

export function installCartObserver() {
  if (window.__demoCartInstalled) {
    throw new Error('Cart observer already installed');
  }

  window.__demoCartInstalled = true;
  const snapshots = [];

  document.addEventListener('click', event => {
    const button = event.target.closest('button');
    if (!event.isTrusted || !button || button.disabled) return;
    if (button.textContent.trim() !== 'Đặt hàng') return;
    if (!button.closest('aside.summary')) return;

    if (snapshots.length) {
      snapshots.push(null);
      return;
    }

    try {
      snapshots.push(readCart());
    } catch {
      snapshots.push(null);
    }
  }, true);

  window.__demoTakeCart = () => {
    const values = snapshots.splice(0);
    return values.length === 1 ? values[0] : null;
  };
}

export function cartObserverScript() {
  return `(() => {
    const readCart = ${readCart.toString()};
    (${installCartObserver.toString()})();
  })();`;
}

export function acceptCheckout(session, snapshot, request) {
  assert.ok(snapshot, 'Missing or ambiguous cart observation');

  const cart = validateCart(snapshot);
  session.begin(snapshot);
  session.submit(request);

  assert.equal(session.active().phase, 'SUBMITTED');
  return cart;
}
