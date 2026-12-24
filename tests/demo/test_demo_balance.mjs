import test from 'node:test';
import assert from 'node:assert/strict';
import {
  formatBalance,
  balanceController
} from './demo-balance.mjs';

for (const [amount, expected] of [
  ['1000.00', '1.000,00 VND'],
  ['900.00', '900,00 VND'],
  ['700.00', '700,00 VND'],
  ['400.00', '400,00 VND'],
  ['0.00', '0,00 VND']
]) {
  test(`format ${amount}`, () => {
    assert.equal(formatBalance({
      amount, currency: 'VND'
    }), expected);
  });
}

for (const data of [
  null,
  {},
  { amount: '-1.00', currency: 'VND' },
  { amount: '100.00', currency: 'USD' },
  { amount: 'NaN', currency: 'VND' },
  { amount: 100, currency: 'VND' },
  { amount: '100.00', currency: 'VND', accountId: 'private' }
]) {
  test(`reject ${JSON.stringify(data)}`, () => {
    assert.throws(() => formatBalance(data));
  });
}

test('default OFF does not read or render', async () => {
  const c = balanceController({
    read: () => assert.fail(),
    render: () => assert.fail()
  });

  await c.activate();
  await c.refresh();
  await c.clear();
});

test('unauthenticated does not read', async () => {
  const c = balanceController({
    enabled: true,
    read: () => assert.fail(),
    render: () => assert.fail()
  });

  await c.refresh();
});

test('refresh reads committed balance again', async () => {
  let amount = '1000.00';
  const output = [];

  const c = balanceController({
    enabled: true,
    read: async () => ({ amount, currency: 'VND' }),
    render: text => output.push(text)
  });

  await c.activate();
  assert.equal(output.at(-1), '1.000,00 VND');

  amount = '700.00';
  await c.refresh();

  assert.equal(output.at(-1), '700,00 VND');

  await c.clear();
  assert.equal(output.at(-1), null);
});

test('read failure removes stale amount', async () => {
  const output = [];

  const c = balanceController({
    enabled: true,
    read: async () => { throw Error('Unavailable'); },
    render: text => output.push(text)
  });

  await c.activate();
  assert.equal(output.at(-1), 'Chưa cập nhật');
});

test('late response after logout is discarded', async () => {
  const pending = Promise.withResolvers();
  const output = [];

  const c = balanceController({
    enabled: true,
    read: () => pending.promise,
    render: text => output.push(text)
  });

  const operation = c.activate();
  await Promise.resolve();
  await c.clear();

  pending.resolve({ amount: '900.00', currency: 'VND' });

  await operation;

  assert.equal(output.at(-1), null);
  assert.ok(!output.includes('900,00 VND'));
});
