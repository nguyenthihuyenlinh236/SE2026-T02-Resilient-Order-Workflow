const orderId = 'ORD-FIXTURE-001';
const createdAt = '2026-10-29T10:00:00Z';
const expireAt = '2026-10-29T10:15:00Z';
const correlationId = 'corr-fixture-001';
const attemptId = '00000003-0000-4000-8000-000000000002';

export const accepted = { orderId, status: 'PENDING', createdAt, expireAt, correlationId };

const order = {
  ...accepted,
  storeId: 'DEMO-STORE',
  items: [{ sku: 'COFFEE-01', quantity: 2, unitPrice: '120000.00', lineTotal: '240000.00' }],
  totalAmount: '240000.00',
  currency: 'VND',
  consentReference: 'CONSENT-FIXTURE-001',
  reservationStatus: 'RESERVED',
  obligationId: '00000004-0000-4000-8000-000000000002',
  currentAttemptId: attemptId,
};
const attempt = { attemptId, paymentId: null, reasonCode: null, retryable: false };
export const checkoutFixture = Object.freeze({
  unknown: { ...order, canRetryPayment: false, retryReason: 'ATTEMPT_ALREADY_OPEN',
    attempts: [{ ...attempt, status: 'UNKNOWN' }] },
  retry: { ...order, canRetryPayment: true, retryReason: null,
    attempts: [{ ...attempt, status: 'FAILED', reasonCode: 'PROVIDER_DECLINED', retryable: true }] },
  confirmed: { ...order, status: 'CONFIRMED', canRetryPayment: false, retryReason: null,
    attempts: [{ ...attempt, status: 'SUCCEEDED', paymentId: 'PAY-FIXTURE-001' }] },
  compensating: { ...order, status: 'COMPENSATING', canRetryPayment: false, retryReason: null,
    attempts: [{ ...attempt, status: 'IN_PROGRESS' }] },
  expiring: { ...order, status: 'EXPIRING', canRetryPayment: false, retryReason: null,
    attempts: [{ ...attempt, status: 'IN_PROGRESS' }] },
  expired: { ...order, status: 'EXPIRED', reservationStatus: 'RELEASED', canRetryPayment: false, retryReason: null,
    attempts: [{ ...attempt, status: 'FAILED' }] },
  failed: { ...order, status: 'FAILED', reservationStatus: 'RELEASED', canRetryPayment: false, retryReason: null,
    attempts: [{ ...attempt, status: 'FAILED' }] },
});

export function createCheckoutMock() {
  const operations = new Map();
  let current = 'unknown';
  let loseResponse = false;
  return {
    scenario(value) { current = value; },
    loseNextResponse() { loseResponse = true; },
    async request(route, options) {
      options.signal?.throwIfAborted();
      if (options.method === 'GET') {
        return route === '/api/v1/orders/' + orderId
          ? Response.json(checkoutFixture[current])
          : Response.json({ error: { code: 'ORDER_NOT_FOUND' } }, { status: 404 });
      }
      const idempotencyKey = options.headers['Idempotency-Key'];
      const prior = operations.get(idempotencyKey);
      if (prior && (prior.body !== options.body || prior.route !== route)) {
        return Response.json({ error: { code: 'IDEMPOTENCY_KEY_CONFLICT' } }, { status: 409 });
      }
      const payload = route === '/api/v1/orders' ? accepted : {
        orderId, obligationId: order.obligationId,
        attemptId: '00000003-0000-4000-8000-000000000003',
        commandId: '00000002-0000-4000-8000-000000000008', status: 'NOT_STARTED',
        reasonCode: null, amount: order.totalAmount, currency: 'VND', acceptedAt: createdAt,
      };
      operations.set(idempotencyKey, { route, body: options.body, payload });
      if (loseResponse) {
        loseResponse = false;
        throw new TypeError('Mất kết nối trong mô phỏng.');
      }
      return Response.json(prior?.payload ?? payload, { status: 202 });
    },
  };
}
