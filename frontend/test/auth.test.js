import test from 'node:test';
import assert from 'node:assert/strict';
import { createSession } from '../src/auth.js';
import { createCatalog } from '../src/catalog.js';

test('login requires bootstrap, rotates before me, and logout clears the token', async () => {
  const calls = [];
  const session = createSession(async (route, options) => {
    calls.push([route.split('/').at(-1), options.headers?.['X-CSRF-TOKEN']]);
    assert.equal(options.credentials, 'same-origin');
    assert.equal(options.cache, 'no-store');
    assert.equal(options.redirect, 'error');
    if (route.endsWith('/csrf')) return Response.json({ headerName: 'X-CSRF-TOKEN', token: String(calls.length) });
    if (route.endsWith('/me')) return Response.json({ principalId: 'a', displayName: 'Khách', roles: ['CUSTOMER'] });
    return new Response(null, { status: 204 });
  });
  await assert.rejects(session.login('a', 'test-only'), { code: 'CSRF_REQUIRED' });
  await session.bootstrap();
  assert.equal((await session.login('a', 'test-only')).principalId, 'a');
  await session.logout();
  await assert.rejects(session.logout(), { code: 'CSRF_REQUIRED' });
  assert.deepEqual(calls, [['csrf', undefined], ['login', '1'], ['csrf', undefined],
    ['me', undefined], ['logout', '3']]);
});

test('abort invalidates a late old-principal catalog response and its ETag', async () => {
  let release;
  let subsequent = false;
  const session = createSession((path, options) => {
    if (subsequent) {
      assert.deepEqual(options.headers, {});
      return Response.json({ storeId: 'DEMO', currency: 'VND', priceVersion: 'b', items: [] });
    }
    return new Promise(resolve => { release = resolve; });
  });
  const catalog = createCatalog(session.request);
  const pending = catalog.load('DEMO');
  session.clear();
  catalog.clear();
  release(Response.json({ storeId: 'DEMO', currency: 'VND', priceVersion: 'a', items: [] },
    { headers: { ETag: '"old"' } }));
  await assert.rejects(pending, { name: 'AbortError' });
  subsequent = true;
  assert.equal((await catalog.load('DEMO')).priceVersion, 'b');
});

test('403 keeps the structured code and never retries a mutation', async () => {
  let attempts = 0;
  const session = createSession(async route => {
    if (route.endsWith('/csrf')) return Response.json({ headerName: 'X-CSRF-TOKEN', token: 'fixture' });
    attempts++;
    return Response.json({ error: { code: 'FORBIDDEN' } }, { status: 403 });
  });
  await session.bootstrap();
  await assert.rejects(session.login('a', 'test-only'), { status: 403, code: 'FORBIDDEN' });
  assert.equal(attempts, 1);
});
