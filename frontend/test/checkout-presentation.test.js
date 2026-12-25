import test from 'node:test';
import assert from 'node:assert/strict';
import { accepted, checkoutFixture } from '../mock/checkout.js';
import { acceptedView, orderView } from '../src/checkout/presentation.js';

test('Create response is receipt of request, with no payment or Order success claim', () => {
  assert.deepEqual(acceptedView(accepted), { heading: 'Đã tiếp nhận yêu cầu',
    detail: 'Đơn hàng đang được xử lý.', orderId: accepted.orderId });
});

test('Order and payment status stay separate, retry follows the literal API permission', () => {
  const { unknown, retry, confirmed, expiring, expired, failed } = checkoutFixture;
  assert.match(orderView(unknown).attempts[0].label, /Chưa xác định/);
  assert.equal(orderView(retry).allowRetry, true);
  assert.equal(orderView({ ...retry, canRetryPayment: undefined }).allowRetry, false);
  assert.equal(orderView({ ...retry, canRetryPayment: 'true' }).allowRetry, false);
  for (const fixture of [unknown, confirmed, expiring, expired, failed]) assert.equal(orderView(fixture).allowRetry, false);
  assert.notEqual(orderView(unknown).heading, orderView(confirmed).heading);
  assert.notEqual(orderView(expiring).heading, orderView(expired).heading);
  assert.match(orderView(retry).attempts[0].reason, /từ chối/);
});
