import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';
import { connect, observer, picture } from './observer.mjs';

const origin = 'https://127.0.0.1:8181';
const orders = '/api/v1/orders';
const orderId = 'ORD-12345678-abcd-abcd-abcd-123456789abc';
const pending = { orderId, status: 'PENDING', correlationId: 'trace', createdAt: '2026-12-22T12:00:00Z' };
const confirmed = { ...pending, status: 'CONFIRMED' };
const customer = { principalId: 'forward-fixture-owner', roles: ['CUSTOMER'] };
const payload = { storeId: 'STORE-001', items: [{ sku: 'SKU-001', quantity: 2 }],
  paymentMethod: 'MOCK_BALANCE', paymentConsent: true };
const headers = { 'Idempotency-Key': 'key', 'X-Correlation-Id': 'trace' };

function fixture(capture = async () => true, expectedQuantity = 2,
    interactiveOptions = {}) {
  const phases = [], ipc = [], bodies = new Map();
  const outcome = Promise.withResolvers();
  const result = outcome.promise.then(() => 'ok', () => 'failed');
  const watcher = observer({ origin, outcome, capture, expectedQuantity,
    ...interactiveOptions, loggedIn() {},
    record: (phase, data) => phases.push({ phase, data }), admit: line => ipc.push(line),
    tab: async (method, { requestId }) => {
      if (method === 'Fetch.continueRequest') return {};
      assert.equal(method, 'Network.getResponseBody');
      return { body: JSON.stringify(await bodies.get(requestId)) };
    } });
  function send(id, name, data) {
    return watcher.accept({ method: 'Network.' + name, params: { requestId: id, ...data } });
  }
  const finish = id => send(id, 'loadingFinished');
  function exchange(id, method, path, status, body, options = {}) {
    const url = (options.origin ?? origin) + path;
    bodies.set(id, body);
    send(id, 'requestWillBeSent', { request: { url, method, headers,
      postData: JSON.stringify(payload), ...options.request } });
    if(options.paused) watcher.accept({method:'Fetch.requestPaused',params:{networkId:id,requestId:'p'+id,request:{url,method},responseStatusCode:status}});
    const response = send(id, 'responseReceived', { response: { url, status } });
    return options.defer ? response : finish(id);
  }
  return { phases, ipc, result, finish, send, exchange, watcher,
    login(user = customer) {
      exchange('login', 'POST', '/api/v1/auth/login', 204);
      return exchange('me', 'GET', '/api/v1/auth/me', 200, user);
    },
    post: (body = pending, options = {}) => exchange('post', 'POST', orders, 202, body, options),
    get: (body = confirmed) => exchange('get', 'GET', orders + '/' + orderId, 200, body),
  };
}

test('GET during POST body retrieval, duplicate CDP events and single IPC', async () => {
  const f = fixture(), body = Promise.withResolvers();
  await f.login();
  f.post(body.promise);
  f.get();
  f.send('get', 'responseReceived', { response: { url: origin + orders + '/' + orderId, status: 200 } });
  f.finish('get');
  assert.equal(f.ipc.length, 0);
  body.resolve(pending);
  assert.equal(await f.result, 'ok');
  assert.deepEqual(f.phases.map(p => p.phase), ['CUSTOMER', 'PENDING', 'GET/UI CONFIRMED']);
  assert.deepEqual(f.ipc, [{ key: 'key', trace: 'trace', payload: JSON.stringify(payload),
    status: 202, admission: pending }]);
});

test('GET finished before POST loadingFinished', async () => {
  const f = fixture();
  await f.login();
  await f.post(pending, { defer: true });
  await f.get();
  assert.equal(f.ipc.length, 0);
  await f.finish('post');
  assert.equal(await f.result, 'ok');
});

test('pending capture cannot block GET validation or regress final phase', async () => {
  const slow = Promise.withResolvers(), seen = Promise.withResolvers();
  const f = fixture(async (_, status) => {
    if (status === 'PENDING') return slow.promise;
    seen.resolve();
    return true;
  });
  await f.login();
  await f.post();
  f.get();
  await seen.promise;
  slow.reject(Error('missed'));
  assert.equal(await f.result, 'ok');
  assert.equal(f.phases.at(-1).data.pendingShot, false);
  assert.equal(f.phases.at(-1).phase, 'GET/UI CONFIRMED');
});

test('UI changed during screenshot, discard stale PENDING', async () => {
  let status = 'PENDING';
  const tab = async method => {
    if (method === 'Runtime.evaluate') return { result: { value: [orderId + ' ' + status, '', false] } };
    status = 'CONFIRMED';
    return { data: 'YQ==' };
  };
  const saved = [];
  assert.equal(await picture(tab, name => saved.push(name), orderId, 'PENDING', () => true), false);
  assert.deepEqual(saved, []);
});

test('POST then GET with both screenshots', async () => {
  const f = fixture();
  await f.login();
  await f.post();
  await f.get();
  assert.equal(await f.result, 'ok');
  assert.equal(f.phases.at(-1).data.confirmedShot, true);
  assert.equal(f.phases.at(-1).data.pendingShot, true);
});

for (const [name, action] of Object.entries({
  'foreign order': f => f.get({ ...confirmed, orderId: 'other' }),
  'wrong trace': f => f.get({ ...confirmed, correlationId: 'other' }),
  'wrong method': f => f.exchange('x', 'POST', orders + '/' + orderId, 200, confirmed),
  'wrong URL': f => f.exchange('x', 'GET', orders + '/different', 200, confirmed),
  'wrong status': f => f.exchange('x', 'GET', orders + '/' + orderId, 202, confirmed),
  'duplicate POST': f => f.exchange('x', 'POST', orders, 202, pending),
  'logout': f => f.exchange('x', 'POST', '/api/v1/auth/logout', 204),
})) {
  test(name, async () => {
    const f = fixture();
    await f.login();
    await f.post();
    await action(f);
    assert.equal(await f.result, 'failed');
    assert.equal(f.ipc.length, 1);
  });
}
for (const [name, action] of Object.entries({
  'premature GET': f => f.get(),
  'wrong origin': f => f.post(pending, { origin: 'https://other' }),
  'wrong POST status': f => f.exchange('x', 'POST', orders, 200, pending),
  'terminal POST': f => f.post(confirmed),
  'missing key': f => f.post(pending, { request: { headers: {} } }),
  'invalid consent': f => f.post(pending, { request: { postData: '{}' } }),
  'foreign session': f => f.exchange('other', 'GET', '/api/v1/auth/me', 200, { ...customer, roles: [] }),
})) {
  test(name, async () => {
    const f = fixture();
    await f.login();
    await action(f);
    assert.equal(await f.result, 'failed');
    assert.equal(f.ipc.length, 0);
  });
}

test('pipe replies bypass observer, deadline and browser exit settle commands', async () => {
  const child = new EventEmitter();
  child.stdio = { 3: new PassThrough(), 4: new PassThrough() };
  let reading, exited = false;
  const { command } = connect(child, () => { reading = command('Network.getResponseBody'); },
    () => { exited = true; }, 50);
  child.stdio[4].write('{"method":"Network.loadingFinished"}\0{"id":1,"result":{"body":"ok"}}\0');
  assert.deepEqual(await reading, { body: 'ok' });
  await assert.rejects(command('Page.captureScreenshot'));
  const unsettled = command('Runtime.evaluate');
  child.emit('exit');
  await assert.rejects(unsettled);
  assert.ok(exited);
});

test('logout during final capture invalidates session', async () => {
  const slow = Promise.withResolvers();
  const f = fixture(async (_, status) => status === 'PENDING' || slow.promise);
  await f.login();
  await f.post();
  await f.get();
  await f.exchange('logout', 'POST', '/api/v1/auth/logout', 204);
  slow.resolve(true);
  await f.watcher.stop();
  assert.equal(await f.result, 'failed');
  assert.equal(f.phases.at(-1).phase, 'PENDING');
});

test('private key visible on page prevents screenshot', async () => {
  const tab = async () => ({ result: { value: [orderId + ' PENDING', 'secret-key', false] } });
  await assert.rejects(picture(tab, assert.fail, orderId, 'PENDING', () => true, 'secret-key'),
    /Unsafe capture/);
});

test('Chromium aborts the empty login body after 204, /me still gates Create', async () => {
  for (const verified of [true, false]) {
    const f = fixture();
    await f.exchange('login', 'POST', '/api/v1/auth/login', 204, null, { defer: true });
    await f.send('login', 'loadingFailed', { errorText: 'net::ERR_ABORTED' });
    if (verified) await f.exchange('me', 'GET', '/api/v1/auth/me', 200, customer);
    await f.post();
    await f.get();
    assert.equal(await f.result, verified ? 'ok' : 'failed');
    assert.equal(f.ipc.length, verified ? 1 : 0);
  }
});

test('abort before login receipt, other network failures and aborted Create remain fatal', async () => {
  for (const phase of ['before', 'other', 'create']) {
    const f = fixture();
    if (phase === 'before') {
      await f.send('login', 'requestWillBeSent', { request: { url: origin + '/api/v1/auth/login', method: 'POST' } });
    } else if (phase === 'other') {
      await f.exchange('login', 'POST', '/api/v1/auth/login', 204, null, { defer: true });
    } else {
      await f.login();
      await f.post(pending, { defer: true });
    }
    await f.send(phase === 'create' ? 'post' : 'login', 'loadingFailed',
      { errorText: phase === 'other' ? 'net::ERR_FAILED' : 'net::ERR_ABORTED' });
    assert.equal(await f.result, 'failed');
    assert.equal(f.ipc.length, 0);
  }
});

for (const quantity of [1, 2, 3]) {
  test(`observer accepts expected quantity ${quantity}`, async () => {
    const f = fixture(undefined, quantity);
    const cart = structuredClone(payload);
    cart.items[0].quantity = quantity;
    await f.login();
    await f.post(pending, {
      request: { postData: JSON.stringify(cart) }
    });
    await f.get();
    assert.equal(await f.result, 'ok');
    assert.equal(f.ipc.length, 1);
    assert.deepEqual(JSON.parse(f.ipc[0].payload), cart);
  });
}

for (const quantity of [0, -1, 1.5, '2', true, null, 2147483648]) {
  test(`reject invalid expected quantity ${quantity}`, () => {
    assert.throws(() => fixture(undefined, quantity), assert.AssertionError);
  });
}

test('fixed regression still rejects unexpected quantity', async () => {
  const f = fixture();
  const cart = structuredClone(payload);
  cart.items[0].quantity = 3;
  await f.login();
  await f.post(pending, {
    request: { postData: JSON.stringify(cart) }
  });
  assert.equal(await f.result, 'failed');
  assert.equal(f.ipc.length, 0);
});


function interactiveCart(quantity) {
  return {
    store: 'Cửa hàng STORE-001',
    sku: 'SKU SKU-001',
    quantity: String(quantity),
    unitPrice: '100,00 VND',
    total: `Tổng tham khảo: ${quantity * 100},00 VND`,
    consent: true
  };
}

async function submitInteractive(f, index, quantity) {
  const admission = {
    ...pending,
    orderId: `ORD-12345678-abcd-abcd-abcd-123456789ab${index}`,
    correlationId: `trace-${index}`
  };

  const cart = structuredClone(payload);
  cart.items[0].quantity = quantity;

  await f.exchange(`post-${index}`, 'POST', orders, 202, admission, {
    request: {
      headers: {
        'Idempotency-Key': `key-${index}`,
        'X-Correlation-Id': `trace-${index}`
      },
      postData: JSON.stringify(cart)
    }
  });

  return admission;
}

async function confirmInteractive(f, index, admission, quantity) {
  await f.exchange(
    `get-${index}`,
    'GET',
    orders + '/' + admission.orderId,
    200,
    {
      ...admission,
      status: 'CONFIRMED',
      currency: 'VND',
      totalAmount: `${quantity * 100}.00`
    }
  );

  await new Promise(resolve => setImmediate(resolve));
}

test('interactive observer completes three orders', async () => {
  const carts = [1, 2, 3];

  const f = fixture(undefined, 2, {
    interactive: true,
    takeCart: async () => interactiveCart(carts.shift()),
    orderLimit: 3
  });

  await f.login();

  for (const q of [1, 2, 3]) {
    const admission = await submitInteractive(f, q, q);

    await confirmInteractive(f, q, admission, q);

    assert.equal(f.ipc.length, q);

    assert.equal(
      f.phases.filter(x => x.phase === 'GET/UI CONFIRMED').length,
      q
    );

    assert.equal(
      f.phases.filter(x => x.phase === 'READY FOR NEXT ORDER').length,
      Math.min(q, 2)
    );
  }

  assert.equal(await f.result, 'ok');
  assert.equal(carts.length, 0);

  assert.equal(
    new Set(f.ipc.map(x => x.key)).size,
    3
  );

  assert.equal(
    new Set(f.ipc.map(x => x.trace)).size,
    3
  );
});

test('interactive observer rejects mismatched cart', async () => {
  const f = fixture(undefined, 2, {
    interactive: true,
    takeCart: async () => interactiveCart(1)
  });

  await f.login();
  await submitInteractive(f, 1, 2);

  assert.equal(await f.result, 'failed');
  assert.equal(f.ipc.length, 0);
});

test('interactive observer rejects missing snapshot', async () => {
  const f = fixture(undefined, 2, {
    interactive: true,
    takeCart: async () => null
  });

  await f.login();
  await submitInteractive(f, 1, 1);

  assert.equal(await f.result, 'failed');
  assert.equal(f.ipc.length, 0);
});

test('interactive observer rejects concurrent checkout', async () => {
  const f = fixture(undefined, 2, {
    interactive: true,
    takeCart: async () => interactiveCart(1)
  });

  await f.login();
  await submitInteractive(f, 1, 1);
  await submitInteractive(f, 2, 1);

  assert.equal(await f.result, 'failed');
  assert.equal(f.ipc.length, 1);
});

test('interactive observer rejects missing screenshots', async () => {
  const f = fixture(async () => false, 2, {
    interactive: true,
    takeCart: async () => interactiveCart(1)
  });

  await f.login();
  const admission = await submitInteractive(f, 1, 1);
  await confirmInteractive(f, 1, admission, 1);

  assert.equal(await f.result, 'failed');
});

test('interactive observer rejects invalid order cap', () => {
  for (const orderLimit of [0, 4, -1, 1.5, true]) {
    assert.throws(() => fixture(undefined, 2, {
      interactive: true,
      takeCart: async () => interactiveCart(1),
      orderLimit
    }));
  }
});

import {verifyProof} from './order-panel.mjs';
for(const variant of ['same','key','trace','payload','differentOrder']){
  test('unified lost 202 '+variant,async()=>{
    let reads=0, drops=0;
    const f=fixture(undefined,2,{interactive:true,orderLimit:1,
      takeCart(){reads++;return interactiveCart(2)},
      panel:{start(){},take(){return true},drop(){drops++;return pending},lost(){},pending(){}}});
    await f.login();
    const request={url:origin+orders,method:'POST',headers,postData:JSON.stringify(payload)};
    await f.send('first','requestWillBeSent',{request});
    await f.watcher.accept({method:'Fetch.requestPaused',params:{networkId:'first',requestId:'p',request,responseStatusCode:202}});
    await f.send('first','loadingFailed',{errorText:'net::ERR_FAILED'});
    assert.equal(f.ipc.length,0);
    const h={...headers};
    if(variant==='key') h['Idempotency-Key']='another';
    if(variant==='trace') h['X-Correlation-Id']='another';
    await f.exchange('retry','POST',orders,202,variant==='differentOrder'?{...pending,orderId:orderId.replace('123','456')}:pending,
      {paused:true,request:{headers:h,postData:request.postData+(variant==='payload'?' ':'')}});
    if(variant==='same') await confirmInteractive(f,1,pending,2);
    assert.equal(await f.result,variant==='same'?'ok':'failed');
    assert.equal(f.ipc.length,variant==='same'?1:0);
    assert.equal(reads,1);assert.equal(drops,1);
  });
}
test('unified checks DB proof against order and totals',()=>{
 const x={round:1,orderId,trace:'trace',eventId:orderId.slice(4),quantity:2,onHand:10,reserved:0,sold:2,debits:1,outbox:1,balance:'800.00'};
 verifyProof(x,pending,1);
 for(const diff of [{orderId:'bad'},{trace:'wrong'},{debits:2},{balance:'900.00'},{reserved:1},{outbox:2}]){
   assert.throws(()=>verifyProof({...x,...diff},pending,1));
 }
});
