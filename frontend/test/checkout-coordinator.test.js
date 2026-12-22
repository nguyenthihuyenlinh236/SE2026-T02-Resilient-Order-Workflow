import test from 'node:test';
import assert from 'node:assert/strict';
import { setTimeout as delay } from 'node:timers/promises';
import { createCoordinator, validSnapshot } from '../src/checkout/coordinator.js';
import { accepted, checkoutFixture, createCheckoutMock } from '../mock/checkout.js';

const a = { principalId: 'a', csrf: 'fixture-a' };
const b = { principalId: 'b', csrf: 'fixture-b' };
const draft = () => ({ storeId: 'STORE', consent: true, lines: [
  { sku: 'SKU', quantity: 2, unitPrice: '99999', availableForOrder: true },
] });
const deferred = () => {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { resolve, promise };
};

test('consent guard, double-click and lost response replay exactly one key and request', async () => {
  const fixture = createCheckoutMock();
  const first = deferred();
  const calls = [];
  const checkout = createCoordinator({ key: () => 'logical-key', request: async (route, options) => {
    calls.push(options);
    if (calls.length === 1) await first.promise;
    return fixture.request(route, options);
  } });
  checkout.setSession(a);
  assert.equal(checkout.create({ ...draft(), consent: false }), undefined);
  const input = draft();
  fixture.loseNextResponse();
  const pending = checkout.create(input);
  assert.equal(checkout.create(input), undefined);
  input.lines[0].quantity = 99;
  first.resolve();
  assert.equal((await pending).kind, 'uncertain');
  assert.equal(calls.length, 1);
  assert.equal((await checkout.retryPending()).kind, 'accepted');
  assert.equal(calls[0].headers['Idempotency-Key'], calls[1].headers['Idempotency-Key']);
  assert.equal(calls[0].body, calls[1].body);
  assert.deepEqual(JSON.parse(calls[0].body), { storeId: 'STORE', items: [{ sku: 'SKU', quantity: 2 }],
    paymentMethod: 'MOCK_BALANCE', paymentConsent: true });
});

test('401 clears active session and pending can only resume for the same verified principal', async () => {
  const calls = [];
  let expirations = 0;
  const checkout = createCoordinator({ onExpired: () => expirations++, request: async (route, options) => {
    calls.push(options);
    return calls.length === 1 ? new Response(null, { status: 401 }) : Response.json(accepted, { status: 202 });
  } });
  checkout.setSession(a);
  assert.equal((await checkout.create(draft())).kind, 'expired');
  assert.equal(expirations, 1);
  assert.equal(checkout.pending(), false);
  checkout.setSession(b);
  assert.equal(checkout.retryPending(), undefined);
  checkout.setSession({ ...a, csrf: 'fresh-fixture' });
  assert.equal(checkout.pending(), true);
  assert.equal((await checkout.retryPending()).kind, 'accepted');
  assert.equal(calls[0].headers['Idempotency-Key'], calls[1].headers['Idempotency-Key']);
  assert.equal(calls[1].headers['X-CSRF-TOKEN'], 'fresh-fixture');
  assert.equal(calls[0].body, calls[1].body);
});

test('a late body after session change cannot expose a prior Order or clear pending Create', async () => {
  const json = deferred();
  const parsing = deferred();
  const seen = [];
  const workflow = createCoordinator({ onOrder: order => seen.push(order), request: async (route, options) => ({
    status: options.method === 'GET' ? 200 : 202, ok: true,
    json() { parsing.resolve(); return json.promise; },
  }) });
  workflow.setSession(a);
  const pending = workflow.refresh(accepted.orderId);
  await parsing.promise;
  workflow.setSession(b);
  json.resolve(checkoutFixture.retry);
  await pending;
  assert.deepEqual(seen, []);
  assert.equal(workflow.retryPayment(accepted.orderId), undefined);

  const mutationJson = deferred();
  const mutationParsing = deferred();
  const mutation = createCoordinator({ request: async () => ({
    status: 202, json() { mutationParsing.resolve(); return mutationJson.promise; },
  }) });
  mutation.setSession(a);
  const create = mutation.create(draft());
  await mutationParsing.promise;
  mutation.setSession(b);
  mutationJson.resolve(accepted);
  assert.equal(await create, undefined);
  assert.equal(mutation.pending(), false);
  mutation.setSession(a);
  assert.equal(mutation.pending(), true);
});

test('poll permits one outstanding GET, stops on terminal and aborts on navigation', async () => {
  const response = deferred();
  const started = deferred();
  let requests = 0;
  let signal;
  const received = deferred();
  const workflow = createCoordinator({ interval: 10, onOrder: order => received.resolve(order),
    request: async (route, options) => {
      requests++;
      signal = options.signal;
      started.resolve();
      return response.promise;
    },
  });
  workflow.setSession(a);
  workflow.poll(accepted.orderId);
  await started.promise;
  await workflow.refresh(accepted.orderId);
  assert.equal(requests, 1);
  workflow.stopPolling();
  assert.equal(signal.aborted, true);
  response.resolve(Response.json(checkoutFixture.confirmed));
  await delay(30);
  assert.equal(requests, 1);
  const terminal = createCoordinator({ interval: 10, onOrder: order => received.resolve(order), request: async () => {
    requests++;
    return Response.json(checkoutFixture.confirmed);
  } });
  terminal.setSession(a);
  terminal.poll(accepted.orderId);
  assert.equal((await received.promise).status, 'CONFIRMED');
  await delay(30);
  assert.equal(requests, 2);
});

test('payment retry requires a current permitted snapshot, handles 409/410 by GET only', async () => {
  for (const status of [409, 410]) {
    const calls = [];
    let state = checkoutFixture.unknown;
    const checkout = createCoordinator({ request: async (route, options) => {
      calls.push(options);
      if (options.method === 'GET') return Response.json(state);
      state = checkoutFixture.unknown;
      return Response.json({ error: { code: 'ATTEMPT_ALREADY_OPEN' } }, { status });
    } });
    checkout.setSession(a);
    await checkout.refresh(accepted.orderId);
    assert.equal(checkout.retryPayment(accepted.orderId), undefined);
    state = checkoutFixture.retry;
    await checkout.refresh(accepted.orderId);
    assert.equal((await checkout.retryPayment(accepted.orderId)).kind, 'refresh');
    assert.deepEqual(calls.map(item => item.method), ['GET', 'GET', 'POST', 'GET']);
    assert.deepEqual(JSON.parse(calls[2].body), { paymentMethod: 'MOCK_BALANCE',
      consentReference: state.consentReference });
    assert.equal(checkout.retryPayment(accepted.orderId), undefined);
  }
  for (const fixture of Object.values(checkoutFixture)) assert.equal(validSnapshot(fixture, accepted.orderId), true);
  assert.equal(validSnapshot({ ...checkoutFixture.confirmed, attempts: [{ attemptId: 'a', status: 'SUCCEEDED' }] },
    accepted.orderId), false);
});

test('Attempt 202 aborts an older GET and a late response cannot grant a new key', async () => {
  const stale = deferred();
  const accepting = deferred();
  const readingAcceptance = deferred();
  const fixture = createCheckoutMock();
  fixture.scenario('retry');
  const seen = [];
  let keys = 0;
  let reads = 0;
  let staleSignal;
  const checkout = createCoordinator({ onOrder: value => seen.push(value), key: () => 'attempt-' + ++keys,
    request: async (route, options) => {
      if (options.method === 'GET' && ++reads === 2) {
        staleSignal = options.signal;
        return stale.promise;
      }
      const response = await fixture.request(route, options);
      if (options.method === 'POST') {
        return { status: response.status, async json() {
          readingAcceptance.resolve();
          await accepting.promise;
          return response.json();
        } };
      }
      return response;
    } });
  checkout.setSession(a);
  const id = accepted.orderId;
  await checkout.refresh(id);
  const pendingRead = checkout.refresh(id);
  const pendingAttempt = checkout.retryPayment(id);
  // The 202 status arrives before its body. An old GET completing now must stay fenced.
  await readingAcceptance.promise;
  assert.equal(staleSignal.aborted, true);
  stale.resolve(Response.json(checkoutFixture.retry));
  assert.equal(await pendingRead, undefined);
  assert.equal(seen.length, 1);
  assert.equal(checkout.retryPayment(id), undefined);
  accepting.resolve();
  const reply = await pendingAttempt;
  assert.equal(reply.kind, 'accepted');
  assert.equal(checkout.retryPayment(id), undefined);
  assert.equal(keys, 1);

  const latest = await checkout.refresh(id);
  assert.equal(latest.currentAttemptId, reply.body.attemptId);
  assert.equal(latest.canRetryPayment, false);
  assert.equal(checkout.retryPayment(id), undefined);
  assert.equal(keys, 1);
});

test('lost Attempt response commits mock history and replays immutable bytes and key', async () => {
  const fixture = createCheckoutMock();
  fixture.scenario('retry');
  const calls = [];
  let keys = 0;
  const checkout = createCoordinator({ key: () => 'attempt-' + ++keys, request: (route, options) => {
    if (options.method === 'POST') calls.push({ route, options });
    return fixture.request(route, options);
  } });
  checkout.setSession(a);
  const id = accepted.orderId;
  const prior = await checkout.refresh(id);
  fixture.loseNextResponse();
  assert.equal((await checkout.retryPayment(id)).kind, 'uncertain');
  assert.equal(checkout.retryPayment(id), undefined);
  const committed = await checkout.refresh(id);
  assert.notEqual(committed.currentAttemptId, prior.currentAttemptId);
  assert.deepEqual(committed.attempts[0], prior.attempts[0]);
  assert.equal(committed.attempts[1].status, 'NOT_STARTED');
  assert.equal(committed.canRetryPayment, false);

  fixture.scenario('retry');
  fixture.scenario('confirmed');
  assert.deepEqual(await checkout.refresh(id), committed);
  const replay = await checkout.retryPending();
  assert.equal(replay.kind, 'accepted');
  assert.equal(replay.body.attemptId, committed.currentAttemptId);
  assert.equal(calls[0].options.body, calls[1].options.body);
  assert.equal(calls[0].options.headers['Idempotency-Key'], calls[1].options.headers['Idempotency-Key']);
  assert.equal(keys, 1);
  const { route, options } = calls[0];
  const other = await fixture.request(route, { ...options,
    headers: { ...options.headers, 'Idempotency-Key': 'new-key' } });
  assert.equal(other.status, 409);
  assert.equal((await other.json()).error.code, 'ATTEMPT_ALREADY_OPEN');
  const exact = await fixture.request(route, options);
  assert.deepEqual(await exact.json(), replay.body);
  assert.deepEqual(await checkout.refresh(id), committed);
});

test('Attempt acceptance body fences a GET started after the 202 status', { timeout: 2000 }, async t => {
  const fixture = createCheckoutMock();
  fixture.scenario('retry');
  const readingBody = deferred();
  const acceptanceBody = deferred();
  const readStarted = deferred();
  const staleResponse = deferred();
  const seen = [];
  const posts = [];
  let keys = 0;
  let reads = 0;
  const checkout = createCoordinator({
    key: () => 'attempt-' + ++keys,
    onOrder: value => seen.push(value),
    async request(route, options) {
      if (options.method === 'GET' && ++reads === 2) {
        readStarted.resolve(options.signal);
        return staleResponse.promise;
      }
      const response = await fixture.request(route, options);
      if (options.method === 'GET') return response;
      posts.push(options.headers['Idempotency-Key']);
      assert.equal(response.status, 202);
      return { status: 202, async json() {
        readingBody.resolve();
        await acceptanceBody.promise;
        return response.json();
      } };
    },
  });
  t.after(() => {
    checkout.setSession(undefined);
    acceptanceBody.resolve();
    staleResponse.resolve(Response.json(checkoutFixture.retry));
  });
  checkout.setSession(a);
  const id = accepted.orderId;
  const prior = await checkout.refresh(id);
  assert.equal(prior.canRetryPayment, true);
  const attempt = checkout.retryPayment(id);
  await readingBody.promise;
  const read = checkout.refresh(id);
  const signal = await readStarted.promise;
  assert.equal(signal.aborted, false);
  acceptanceBody.resolve();
  const result = await attempt;
  assert.equal(result.kind, 'accepted');
  assert.equal(result.operation, 'attempt');
  assert.equal(result.body.orderId, id);
  assert.notEqual(result.body.attemptId, prior.currentAttemptId);
  assert.equal(signal.aborted, true);
  // The transport deliberately completes despite the abort.
  staleResponse.resolve(Response.json(checkoutFixture.retry));
  assert.equal(await read, undefined);
  assert.deepEqual(seen, [prior]);
  assert.equal(checkout.retryPayment(id), undefined);
  assert.deepEqual(posts, ['attempt-1']);
  assert.equal(keys, 1);
  const latest = await checkout.refresh(id);
  assert.equal(latest.currentAttemptId, result.body.attemptId);
  assert.equal(latest.canRetryPayment, false);
});

test('polling 401 isolates an uncertain Attempt until explicit same-principal replay', { timeout: 2000 }, async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const fixture = createCheckoutMock();
  fixture.scenario('retry');
  const pollStarted = deferred();
  const pollResponse = deferred();
  const expired = deferred();
  const posts = [];
  let reads = 0;
  let keys = 0;
  let expirations = 0;
  const checkout = createCoordinator({
    interval: 10,
    key: () => 'attempt-' + ++keys,
    onExpired() { expirations++; expired.resolve(); },
    request(route, options) {
      if (options.method === 'POST') posts.push({ route, options });
      if (options.method === 'GET' && ++reads === 2) {
        pollStarted.resolve(options.signal);
        return pollResponse.promise;
      }
      return fixture.request(route, options);
    },
  });
  t.after(() => {
    checkout.setSession(undefined);
    pollResponse.resolve(new Response(null, { status: 401 }));
  });
  checkout.setSession(a);
  const id = accepted.orderId;
  const route = '/api/v1/orders/' + id;
  const prior = await checkout.refresh(id);
  assert.equal(prior.canRetryPayment, true);
  fixture.loseNextResponse();
  assert.equal((await checkout.retryPayment(id)).kind, 'uncertain');
  assert.equal(checkout.pending(), true);
  const committed = await (await fixture.request(route, { method: 'GET' })).json();
  assert.notEqual(committed.currentAttemptId, prior.currentAttemptId);
  assert.equal(committed.attempts.length, prior.attempts.length + 1);

  checkout.poll(id);
  t.mock.timers.tick(0);
  const signal = await pollStarted.promise;
  pollResponse.resolve(new Response(null, { status: 401 }));
  await expired.promise;
  await new Promise(resolve => setImmediate(resolve));
  t.mock.timers.tick(30);
  assert.equal(signal.aborted, true);
  assert.equal(expirations, 1);
  assert.equal(reads, 2);
  assert.equal(checkout.retryPayment(id), undefined);
  assert.equal(posts.length, 1);

  checkout.setSession(b);
  assert.equal(checkout.pending(), false);
  assert.equal(checkout.retryPending(), undefined);
  checkout.setSession({ ...a, csrf: 'fresh-fixture-a' });
  assert.equal(checkout.pending(), true);
  t.mock.timers.tick(30);
  assert.equal(posts.length, 1);
  const replay = await checkout.retryPending();
  assert.equal(replay.kind, 'accepted');
  assert.equal(replay.body.orderId, id);
  assert.equal(replay.body.attemptId, committed.currentAttemptId);
  assert.equal(posts.length, 2);
  for (const post of posts) assert.equal(post.route, route + '/payment-attempts');
  assert.equal(posts[0].options.body, posts[1].options.body);
  assert.deepEqual(JSON.parse(posts[1].options.body), {
    paymentMethod: 'MOCK_BALANCE', consentReference: prior.consentReference,
  });
  assert.equal(posts[0].options.headers['Idempotency-Key'], 'attempt-1');
  assert.equal(posts[1].options.headers['Idempotency-Key'], 'attempt-1');
  assert.equal(posts[0].options.headers['X-CSRF-TOKEN'], a.csrf);
  assert.equal(posts[1].options.headers['X-CSRF-TOKEN'], 'fresh-fixture-a');
  assert.equal(keys, 1);
  assert.deepEqual(await (await fixture.request(route, { method: 'GET' })).json(), committed);
});

test('failed or invalid refresh revokes eligibility until a valid current-order GET', async () => {
  let state = Response.json(checkoutFixture.retry);
  let keys = 0;
  let posts = 0;
  const checkout = createCoordinator({ key: () => 'attempt-' + ++keys, request: async (route, options) => {
    if (options.method === 'GET') return state;
    posts++;
    return Response.json({ orderId: accepted.orderId, attemptId: 'new-attempt' }, { status: 202 });
  } });
  checkout.setSession(a);
  const id = accepted.orderId;
  for (const bad of [new Response(null, { status: 500 }),
    Response.json({ ...checkoutFixture.retry, orderId: 'ORD-OTHER' }),
    Response.json({ ...checkoutFixture.retry, currentAttemptId: 'missing' }),
    Response.json({ error: { code: 'ORDER_ACCESS_DENIED' } }, { status: 403 }),
    Response.json({ ...checkoutFixture.retry, canRetryPayment: 'true' }),
    ...['UNKNOWN', 'IN_PROGRESS'].map(status => Response.json({
      ...checkoutFixture.retry, attempts: [{ ...checkoutFixture.retry.attempts[0], status }],
    }))]) {
    state = Response.json(checkoutFixture.retry);
    assert.equal((await checkout.refresh(id)).canRetryPayment, true);
    state = bad;
    assert.equal(await checkout.refresh(id), undefined);
    assert.equal(checkout.retryPayment(id), undefined);
    assert.equal(keys, 0);
    assert.equal(posts, 0);
  }
  state = Response.json(checkoutFixture.retry);
  await checkout.refresh(id);
  assert.equal((await checkout.retryPayment(id)).kind, 'accepted');
  assert.equal(checkout.retryPayment(id), undefined);
  assert.equal(keys, 1);
  assert.equal(posts, 1);
});

test('confirmed mock order has a committed reservation', async () => {
  const fixture = createCheckoutMock();
  fixture.scenario('confirmed');
  const response = await fixture.request('/api/v1/orders/' + accepted.orderId, { method: 'GET' });
  const order = await response.json();
  assert.equal(order.status, 'CONFIRMED');
  assert.equal(order.reservationStatus, 'COMMITTED');
});

test('only a first validation rejection releases Create, never a rejected replay', async () => {
  const fixture = createCheckoutMock();
  const calls = [];
  let keys = 0;
  let status = 400;
  const checkout = createCoordinator({ key: () => 'key-' + ++keys, request(route, options) {
    calls.push(options);
    if (status === 202) return fixture.request(route, options);
    if (!status) throw new Error('offline');
    const code = status === 409 ? 'IDEMPOTENCY_KEY_CONFLICT' : 'VALIDATION_ERROR';
    return Response.json({ error: { code } }, { status });
  } });
  checkout.setSession(a);
  assert.equal((await checkout.create(draft())).kind, 'rejected');
  assert.equal(checkout.pending(), false);
  status = 202;
  fixture.loseNextResponse();
  assert.equal((await checkout.create(draft())).kind, 'uncertain');
  for (status of [409, 400, 500, 0]) {
    assert.equal((await checkout.retryPending()).kind, 'uncertain');
    assert.equal(checkout.pending(), true);
    assert.equal(checkout.create(draft()), undefined);
  }
  status = 202;
  assert.equal((await checkout.retryPending()).kind, 'accepted');
  assert.equal(keys, 2);
  assert.equal(calls.length, 7);
  for (const call of calls.slice(1)) {
    assert.equal(call.headers['Idempotency-Key'], 'key-2');
    assert.equal(call.body, calls[1].body);
  }
});
