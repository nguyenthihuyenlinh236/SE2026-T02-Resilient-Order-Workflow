import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createCatalog, parseCatalog, validStore } from '../src/catalog.js';

const data = JSON.parse(await readFile(new URL('../mock/catalog.json', import.meta.url)));

test('mock fixtures meet catalog contract and include an empty store', () => {
  for (const [id, fixture] of Object.entries(data)) assert.equal(parseCatalog(fixture, id), fixture);
  assert.deepEqual(data['EMPTY-STORE'].items, []);
  assert.throws(() => parseCatalog({ ...data['DEMO-STORE'], items: [{ unitPrice: 1 }] }, 'DEMO-STORE'));
  assert.equal(validStore('../other'), false);
});

test('conditional catalog fetch reuses only same-store representation and clears on reset', async () => {
  let calls = 0;
  const catalog = createCatalog(async (path, options) => {
    const store = new URL(path, 'https://example.test').searchParams.get('storeId');
    calls++;
    if (calls === 2) {
      assert.equal(options.headers['If-None-Match'], '"store-fixture"');
      return new Response(null, { status: 304 });
    }
    assert.deepEqual(options.headers, {});
    return Response.json(data[store], { headers: { ETag: '"store-fixture"' } });
  });
  assert.deepEqual(await catalog.load('DEMO-STORE'), data['DEMO-STORE']);
  assert.deepEqual(await catalog.load('DEMO-STORE'), data['DEMO-STORE']);
  assert.deepEqual(await catalog.load('EMPTY-STORE'), data['EMPTY-STORE']);
  catalog.clear();
  await catalog.load('DEMO-STORE');
});

test('a network failure is propagated without manufacturing catalog data', async () => {
  const catalog = createCatalog(() => { throw new TypeError('offline'); });
  await assert.rejects(catalog.load('DEMO-STORE'), /offline/);
});

test('catalog rejects wrong currency, non-string version, bad money and duplicate or blank SKU', () => {
  const source = data['DEMO-STORE'];
  for (const patch of [{ currency: 'USD' }, { priceVersion: 4 }, { priceVersion: ' ' },
    { items: [source.items[0], source.items[0]] },
    ...['0', '00.10', '1.001', '1000000000000', '1e2'].map(unitPrice => ({ items: [{ ...source.items[0], unitPrice }] })),
    { items: [{ ...source.items[0], sku: ' ' }] }]) {
    assert.throws(() => parseCatalog({ ...source, ...patch }, source.storeId), TypeError);
  }
});
