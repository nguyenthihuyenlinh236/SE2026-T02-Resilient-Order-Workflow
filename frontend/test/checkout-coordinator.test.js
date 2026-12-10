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
