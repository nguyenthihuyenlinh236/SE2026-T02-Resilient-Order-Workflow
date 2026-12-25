import { test } from 'node:test';
import assert from 'node:assert/strict';
import { PassThrough } from 'node:stream';
import { openInput, watchBalance } from './balance-pipe.mjs';

test('private pipe keeps credential frame separate', async () => {
  const i = new PassThrough(), o = new PassThrough();
  const pipe = openInput(i, o);
  i.write('{"username":"test"}\n');
  assert.deepEqual(await pipe.login(), {username:'test'});
  const value = pipe.read();
  assert.equal(o.read().toString(), 'BALANCE_VERIFIED_OWNER\n');
  i.write('{"amount":"900.00","currency":"VND"}\n');
  assert.equal((await value).amount, '900.00');
  pipe.close();
});

function fixture(t, read, valid = true) {
  const draws = [];
  const w = watchBalance(async (_, {expression:e}) => {
    if (e.includes('function renderBalance')) draws.push(e.split(')(').at(-1));
    return {result:{value: e.includes('function owner') ? valid : !e.includes('__rowNav')}};
  }, {contextId: async () => 1}, {read}, 'https://demo.invalid');
  w.activate();
  t.after(() => w.stop());
  return {w,draws};
}
test('wrong owner cannot request an amount', async t => {
  let count = 0;
  const {w} = fixture(t, () => count++, false);
  await w.capture('CONFIRMED');
  assert.equal(count,0);
});
test('read failure replaces amount', async t => {
  let calls = 0;
  const {w,draws} = fixture(t, () => ++calls === 1 ? {amount:'900.00',currency:'VND'} : {});
  await w.capture('CONFIRMED');
  assert.match(draws.at(-1),/900,00/);
  await w.capture('CONFIRMED');
  assert.match(draws.at(-1),/Chưa cập nhật/);
});
test('logout invalidates an in-flight response', async t => {
  const start = Promise.withResolvers(), end = Promise.withResolvers();
  const {w,draws} = fixture(t, () => {start.resolve(); return end.promise;});
  const op = w.capture('CONFIRMED');
  await start.promise;
  w.accept({method:'Network.requestWillBeSent',params:{request:{url:'https://demo.invalid/api/v1/auth/logout'}}});
  end.resolve({amount:'900.00',currency:'VND'});
  await op;
  assert.ok(!draws.some(x=>x.includes('900,00')));
});
