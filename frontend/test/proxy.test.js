import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { once } from 'node:events';
import https from 'node:https';
import { createProxy } from '../scripts/proxy.mjs';

test('proxy verifies TLS, limits routes and bodies, preserves cookies, and rejects redirects', async () => {
  const tmp = mkdtempSync(join(tmpdir(), 'row-proxy-'));
  const certFile = join(tmp, 'cert.pem');
  const keyFile = join(tmp, 'key.pem');
  execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
    '-subj', '/CN=localhost', '-addext', 'subjectAltName=IP:127.0.0.1', '-keyout', keyFile,
    '-out', certFile], { stdio: 'ignore' });
  const cert = readFileSync(certFile);
  const tls = { cert, key: readFileSync(keyFile) };
  let seen;
  const target = https.createServer(tls, (req, res) => {
    seen = req.headers;
    if (req.url.endsWith('logout')) return res.writeHead(302, {
      Location: 'https://outside.invalid', 'Set-Cookie': 'leak=forbidden',
    }).end();
    res.writeHead(200, { 'Set-Cookie': ['a=b; HttpOnly; Secure; SameSite=Lax', 'c=d; Secure'],
      'X-Correlation-Id': 'fixture', 'Cache-Control': 'public', 'X-Forwarded-For': 'ignore' }).end('{}');
  });
  const gateway = https.createServer(tls);
  try {
    target.listen(0, '127.0.0.1');
    await once(target, 'listening');
    gateway.listen(0, '127.0.0.1');
    await once(gateway, 'listening');
    const frontend = 'https://127.0.0.1:' + gateway.address().port;
    const upstream = 'https://127.0.0.1:' + target.address().port;
    const env = { ORDER_UPSTREAM: upstream, FRONTEND_ORIGIN: frontend, ORDER_CA_FILE: certFile };
    gateway.on('request', createProxy(env));

    const request = (path, method, headers = {}, body) => new Promise((resolve, reject) => {
      const req = https.request(frontend, { path, method, headers, ca: cert }, response => {
        response.resume();
        response.on('end', () => resolve(response));
      });
      req.on('error', reject);
      req.end(body);
    });
    const valid = await request('/api/v1/auth/me', 'GET', {
      Origin: frontend, Cookie: 'session=fixture', 'X-Forwarded-For': 'fake',
      Connection: 'x-correlation-id', 'X-Correlation-Id': 'strip',
    });
    assert.equal(valid.statusCode, 200);
    assert.deepEqual(valid.headers['set-cookie'], ['a=b; HttpOnly; Secure; SameSite=Lax', 'c=d; Secure']);
    assert.equal(valid.headers['x-correlation-id'], 'fixture');
    assert.equal(valid.headers['cache-control'], 'no-store');
    assert.equal(seen.cookie, 'session=fixture');
    assert.equal(seen.origin, upstream);
    assert.equal(seen['x-forwarded-for'], undefined);
    assert.equal(seen['x-correlation-id'], undefined);
    assert.equal((await request('/api/v1/auth/me', 'POST')).statusCode, 404);
    assert.equal((await request('/internal/v1/test', 'GET')).statusCode, 404);
    assert.equal((await request('/api/v1/auth/me', 'GET', { Origin: 'https://outside.invalid' })).statusCode, 403);
    assert.equal((await request('/api/v1/auth/login', 'POST', {}, 'x'.repeat(9000))).statusCode, 413);
    const redirect = await request('/api/v1/auth/logout', 'POST');
    assert.equal(redirect.statusCode, 502);
    assert.equal(redirect.headers.location, undefined);
    assert.equal(redirect.headers['set-cookie'], undefined);
    const orders = '/api/v1/orders';
    const headers = { Origin: frontend, 'Content-Type': 'application/json', 'Idempotency-Key': 'create-1',
      'X-CSRF-TOKEN': 'csrf', 'X-Correlation-Id': 'trace', 'X-Client-Id': 'ignored', Authorization: 'ignored' };
    assert.equal((await request(orders, 'POST', headers, '{}')).statusCode, 200);
    assert.equal(seen['idempotency-key'], 'create-1');
    assert.equal(seen['x-csrf-token'], 'csrf');
    assert.equal(seen['x-correlation-id'], 'trace');
    assert.equal(seen.origin, upstream);
    assert.equal(seen['x-client-id'], undefined);
    assert.equal(seen.authorization, undefined);
    assert.equal((await request(orders + '/ORD-1_A', 'GET', headers)).statusCode, 200);
    assert.equal(seen['idempotency-key'], undefined);
    for (const suffix of ['', '/', '/-bad', '/A.B', '/a%2Fb', '/a/b', '/a?query=1', '/a?',
      '/a/payment-attempts', '/' + 'x'.repeat(129)]) {
      assert.equal((await request(orders + suffix, 'GET')).statusCode, 404, suffix);
    }
    for (const suffix of ['/ORD-1', '/ORD-1/payment-attempts', '?q=1']) {
      assert.equal((await request(orders + suffix, 'POST', headers)).statusCode, 404);
    }
    for (const header of ['Origin', 'X-CSRF-TOKEN', 'Idempotency-Key']) {
      const partial = { ...headers };
      delete partial[header];
      assert.equal((await request(orders, 'POST', partial)).statusCode, header === 'Idempotency-Key' ? 400 : 403);
    }
    for (const value of ['two keys', 'x'.repeat(513), ['a', 'b']]) {
      assert.equal((await request(orders, 'POST', { ...headers, 'Idempotency-Key': value })).statusCode, 400);
    }
    assert.equal((await request(orders, 'POST', { ...headers, Origin: 'https://outside.invalid' })).statusCode, 403);
    assert.equal((await request(orders, 'POST', { ...headers, Connection: 'x-csrf-token' })).statusCode, 403);
    gateway.removeAllListeners('request');
    gateway.on('request', createProxy({ ...env, ORDER_CA_FILE: undefined }));
    assert.equal((await request('/api/v1/auth/me', 'GET')).statusCode, 502);
  } finally {
    gateway.close();
    target.close();
    rmSync(tmp, { recursive: true });
  }
});
