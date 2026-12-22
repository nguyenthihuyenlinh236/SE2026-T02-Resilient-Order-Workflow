const terminal = new Set(['CONFIRMED', 'FAILED', 'EXPIRED']);
const orderStates = new Set([...terminal, 'PENDING', 'EXPIRING', 'COMPENSATING', 'COMPENSATION_FAILED']);
const attemptStates = new Set(['NOT_STARTED', 'IN_PROGRESS', 'UNKNOWN', 'FAILED', 'SUCCEEDED']);

export function validSnapshot(order, id) {
  return order?.orderId === id && orderStates.has(order.status) && typeof order.canRetryPayment === 'boolean'
    && Array.isArray(order.attempts)
    && order.attempts.every(attempt => typeof attempt?.attemptId === 'string'
      && attemptStates.has(attempt.status) && (attempt.status !== 'SUCCEEDED' || !!attempt.paymentId))
    && (order.currentAttemptId == null || order.attempts.some(attempt => attempt.attemptId === order.currentAttemptId))
    && (!order.canRetryPayment || (order.status === 'PENDING' && order.reservationStatus === 'RESERVED'
      && typeof order.consentReference === 'string' && !!order.consentReference.trim()
      && order.attempts.some(attempt => attempt.attemptId === order.currentAttemptId
        && attempt.status === 'FAILED' && attempt.retryable === true)));
}

export function createCoordinator({ request, pendingByPrincipal = new Map(), key = () => crypto.randomUUID(), onExpired = () => {},
  onOrder = () => {}, onReadError = () => {}, interval = 2000 }) {
  let session;
  let scope = new AbortController();
  let read;
  let mutation;
  let timer;
  let polling = 0;
  let snapshot;

  function abortRead() {
    read?.abort();
    read = undefined;
  }

  function invalidateSnapshot() {
    snapshot = undefined;
    abortRead();
  }

  function stopPolling() {
    polling++;
    clearTimeout(timer);
    abortRead();
  }

  function setSession(verified) {
    stopPolling();
    scope.abort();
    scope = new AbortController();
    session = verified;
    snapshot = undefined;
    mutation = undefined;
  }

  function expired(epoch) {
    if (scope !== epoch) return;
    setSession(undefined);
    onExpired();
  }

  async function refresh(orderId) {
    if (!session || read) return;
    const epoch = scope;
    const active = new AbortController();
    read = active;
    const signal = AbortSignal.any([epoch.signal, active.signal]);
    try {
      const response = await request('/api/v1/orders/' + encodeURIComponent(orderId), { method: 'GET', signal });
      signal.throwIfAborted();
      if (response.status === 401) expired(epoch);
      if (!response.ok) throw Object.assign(new Error('Không tải được đơn hàng.'), { status: response.status });
      const order = await response.json();
      signal.throwIfAborted();
      if (!validSnapshot(order, orderId)) throw new TypeError('Snapshot đơn hàng không hợp lệ.');
      snapshot = order;
      onOrder(order);
      return order;
    } catch (error) {
      if (!signal.aborted) {
        snapshot = undefined;
        onReadError(error);
      }
    } finally {
      if (read === active) read = undefined;
    }
  }

  function poll(orderId) {
    stopPolling();
    const epoch = scope;
    const current = polling;
    const next = async () => {
      await refresh(orderId);
      if (epoch === scope && current === polling && session) {
        if (snapshot?.orderId === orderId && terminal.has(snapshot.status)) return;
        timer = setTimeout(next, interval);
      }
    };
    timer = setTimeout(next, 0);
  }

  async function send(operation, replay = false) {
    const owner = session;
    const epoch = scope;
    if (!owner?.csrf || mutation || operation.owner !== owner.principalId) return;
    mutation = operation;
    try {
      const response = await request(operation.route, {
        method: 'POST', body: operation.body, signal: epoch.signal,
        headers: { 'Content-Type': 'application/json', 'Idempotency-Key': operation.key, 'X-CSRF-TOKEN': owner.csrf },
      });
      epoch.signal.throwIfAborted();
      if (response.status === 401) {
        expired(epoch);
        return { kind: 'expired' };
      }
      if (response.status >= 500 || response.status === 403) return { kind: 'uncertain', status: response.status };
      if (operation.kind === 'attempt' && response.status === 202) invalidateSnapshot();
      const body = await response.json();
      epoch.signal.throwIfAborted();
      if (response.status === 202) {
        if (typeof body.orderId !== 'string' || !body.orderId
            || (operation.kind === 'create' && (body.status !== 'PENDING'
              || !body.createdAt || !body.expireAt || !body.correlationId))
            || (operation.kind === 'attempt' && (body.orderId !== operation.orderId || !body.attemptId))) {
          return { kind: 'uncertain' };
        }
        // Also fence reads started while the acceptance body was being parsed.
        if (operation.kind === 'attempt') invalidateSnapshot();
        pendingByPrincipal.delete(owner.principalId);
        return { kind: 'accepted', body, operation: operation.kind };
      }
      // A rejected replay says nothing about the original Create's effect.
      if (operation.kind === 'create' && replay) return { kind: 'uncertain', status: response.status };
      if (operation.kind === 'attempt' && (response.status === 410
          || response.status === 409 && body?.error?.code === 'ATTEMPT_ALREADY_OPEN')) {
        pendingByPrincipal.delete(owner.principalId);
        invalidateSnapshot();
        await refresh(operation.orderId);
        return epoch === scope ? { kind: 'refresh' } : undefined;
      }
      if (response.status === 409) return { kind: 'conflict' };
      if (response.status === 400) pendingByPrincipal.delete(owner.principalId);
      return { kind: 'rejected', status: response.status };
    } catch {
      if (epoch === scope) return { kind: 'uncertain' };
    } finally {
      if (epoch === scope) mutation = undefined;
    }
  }

  function begin(kind, route, body, orderId) {
    if (!session?.csrf || mutation || pendingByPrincipal.has(session.principalId)) return;
    const operation = Object.freeze({ owner: session.principalId, kind, route,
      body: JSON.stringify(body), key: key(), orderId });
    pendingByPrincipal.set(operation.owner, operation);
    return send(operation);
  }

  return {
    setSession, poll, refresh, stopPolling,
    pending: () => !!session && pendingByPrincipal.has(session.principalId),
    retryPending() {
      const operation = session && pendingByPrincipal.get(session.principalId);
      if (operation) return send(operation, true);
    },
    create({ storeId, lines, consent }) {
      if (consent !== true || typeof storeId !== 'string' || !storeId.trim() || lines.length < 1 || lines.length > 100
          || lines.some(line => !line.availableForOrder || typeof line.sku !== 'string' || !line.sku.trim()
            || !Number.isInteger(line.quantity) || line.quantity < 1 || line.quantity > 2147483647)) return;
      return begin('create', '/api/v1/orders', { storeId,
        items: lines.map(({ sku, quantity }) => ({ sku, quantity })), paymentMethod: 'MOCK_BALANCE', paymentConsent: true });
    },
    retryPayment(orderId) {
      if (snapshot?.orderId !== orderId || snapshot.canRetryPayment !== true) return;
      return begin('attempt', '/api/v1/orders/' + encodeURIComponent(orderId) + '/payment-attempts',
        { paymentMethod: 'MOCK_BALANCE', consentReference: snapshot.consentReference }, orderId);
    },
  };
}
