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
    attempts: [{ ...attempt, status: 'SUCCEEDED' }] },
  expiring: { ...order, status: 'EXPIRING', canRetryPayment: false, retryReason: null,
    attempts: [{ ...attempt, status: 'IN_PROGRESS' }] },
  expired: { ...order, status: 'EXPIRED', canRetryPayment: false, retryReason: null,
    attempts: [{ ...attempt, status: 'FAILED' }] },
  failed: { ...order, status: 'FAILED', canRetryPayment: false, retryReason: null,
    attempts: [{ ...attempt, status: 'FAILED' }] },
});
