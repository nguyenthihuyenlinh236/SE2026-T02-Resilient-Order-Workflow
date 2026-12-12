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
  confirmed: { ...order, status: 'CONFIRMED', reservationStatus: 'COMMITTED', canRetryPayment: false, retryReason: null,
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
  let current = checkoutFixture.unknown;
  let attemptAccepted = false;
  let loseResponse = false;

  function respond(payload) {
    if (loseResponse) {
      loseResponse = false;
      throw new TypeError('Mất kết nối trong mô phỏng.');
    }
    return Response.json(payload, { status: 202 });
  }

  return {
    scenario(value) {
      // Scenario selection previews the initial fixture without resetting an accepted Attempt.
      if (!attemptAccepted && Object.hasOwn(checkoutFixture, value)) current = checkoutFixture[value];
    },
    loseNextResponse() { loseResponse = true; },
    async request(route, options) {
      options.signal?.throwIfAborted();
      if (options.method === 'GET') {
        return route === '/api/v1/orders/' + orderId
          ? Response.json(current)
          : Response.json({ error: { code: 'ORDER_NOT_FOUND' } }, { status: 404 });
      }
      const idempotencyKey = options.headers['Idempotency-Key'];
      const prior = operations.get(idempotencyKey);
      if (prior) {
        return prior.body === options.body && prior.route === route
          ? respond(prior.payload)
          : Response.json({ error: { code: 'IDEMPOTENCY_KEY_CONFLICT' } }, { status: 409 });
      }
      if (route === '/api/v1/orders') {
        operations.set(idempotencyKey, { route, body: options.body, payload: accepted });
        return respond(accepted);
      }
      if (route !== '/api/v1/orders/' + orderId + '/payment-attempts') {
        return Response.json({ error: { code: 'ORDER_NOT_FOUND' } }, { status: 404 });
      }
      if (!current.canRetryPayment) {
        return Response.json({ error: { code: 'ATTEMPT_ALREADY_OPEN' } }, { status: 409 });
      }
      const payload = {
        orderId, obligationId: order.obligationId,
        attemptId: '00000003-0000-4000-8000-000000000003',
        commandId: '00000002-0000-4000-8000-000000000008', status: 'NOT_STARTED',
        reasonCode: null, amount: order.totalAmount, currency: 'VND', acceptedAt: createdAt,
      };
      operations.set(idempotencyKey, { route, body: options.body, payload });
      current = { ...current, currentAttemptId: payload.attemptId, canRetryPayment: false,
        retryReason: 'ATTEMPT_ALREADY_OPEN', attempts: [...current.attempts,
          { attemptId: payload.attemptId, paymentId: null, status: payload.status,
            reasonCode: payload.reasonCode, retryable: false }] };
      attemptAccepted = true;
      return respond(payload);
    },
  };
}
