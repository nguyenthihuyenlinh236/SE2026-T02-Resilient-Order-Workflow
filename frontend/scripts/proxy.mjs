import https from 'node:https';
import { readFileSync } from 'node:fs';

const routes = new Map([
  ['/api/v1/auth/csrf', 'GET'], ['/api/v1/auth/me', 'GET'],
  ['/api/v1/auth/login', 'POST'], ['/api/v1/auth/logout', 'POST'],
  ['/api/v1/catalog/items', 'GET'], ['/api/v1/orders', 'POST'],
]);
const requestHeaders = ['accept', 'content-type', 'cookie', 'if-none-match', 'x-csrf-token',
  'x-correlation-id', 'sec-fetch-site'];
const responseHeaders = ['content-type', 'set-cookie', 'etag', 'x-correlation-id', 'retry-after'];
const LIMIT = 8192;
const RESPONSE_LIMIT = 4 * 1024 * 1024;

function origin(value) {
  const url = new URL(value);
  if (url.protocol !== 'https:' || url.username || url.password || url.href !== url.origin + '/') {
    throw new Error('Configure an HTTPS origin without credentials or a path.');
  }
  return url;
}

function failure(response, status, code) {
  response.writeHead(status, { 'Cache-Control': 'no-store', 'Content-Type': 'application/json' })
    .end(JSON.stringify({ error: { code } }));
}

function selectHeaders(headers, allowed) {
  const removed = new Set(String(headers.connection ?? '').toLowerCase().split(',').map(value => value.trim()));
  return Object.fromEntries(allowed.filter(key => headers[key] !== undefined && !removed.has(key))
    .map(key => [key, headers[key]]));
}

export function createProxy(env) {
  const upstream = origin(env.ORDER_UPSTREAM);
  const frontend = origin(env.FRONTEND_ORIGIN);
  const ca = env.ORDER_CA_FILE ? readFileSync(env.ORDER_CA_FILE) : undefined;
  return async (request, response) => {
    if (request.headers.host !== frontend.host || (request.headers.origin && request.headers.origin !== frontend.origin)
        || ['cross-site', 'same-site'].includes(request.headers['sec-fetch-site'])) {
      return failure(response, 403, 'FORBIDDEN');
    }
    let url;
    try {
      url = new URL(request.url, frontend);
    } catch {
      return failure(response, 400, 'INVALID_REQUEST');
    }
    const create = url.pathname === '/api/v1/orders';
    const detail = /^\/api\/v1\/orders\/[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(url.pathname);
    const method = detail ? 'GET' : routes.get(url.pathname);
    if (url.origin !== frontend.origin || method !== request.method
        || ((create || detail) && request.url !== url.pathname)
        || request.url.split('?')[0] !== url.pathname || (url.search && url.pathname !== '/api/v1/catalog/items')) {
      return failure(response, 404, 'NOT_FOUND');
    }
    const headers = selectHeaders(request.headers, create ? [...requestHeaders, 'idempotency-key'] : requestHeaders);
    if (create) {
      if (request.headers.origin !== frontend.origin || !headers['x-csrf-token']) {
        return failure(response, 403, 'FORBIDDEN');
      }
      if (!/^[!-~]{1,512}$/.test(headers['idempotency-key'] ?? '')
          || request.headersDistinct['idempotency-key']?.length !== 1
          || request.headersDistinct['x-csrf-token']?.length !== 1
          || !/^application\/json(?:;\s*charset=utf-8)?$/i.test(headers['content-type'] ?? '')) {
        return failure(response, 400, 'INVALID_REQUEST');
      }
    }
    const chunks = [];
    let size = 0;
    const bodyTimer = setTimeout(() => request.destroy(), 5000);
    try {
      for await (const chunk of request) {
        size += chunk.length;
        if (size > (create ? 64 * 1024 : LIMIT)) {
          failure(response, 413, 'BODY_TOO_LARGE');
          return;
        }
        chunks.push(chunk);
      }
    } catch {
      if (!response.destroyed) failure(response, 400, 'INVALID_REQUEST');
      return;
    } finally {
      clearTimeout(bodyTimer);
    }

    if (detail && size) return failure(response, 400, 'INVALID_REQUEST');
    if (request.headers.origin) headers.origin = upstream.origin;
    if (size || request.method === 'POST') headers['content-length'] = size;
    const target = new URL(url.pathname + url.search, upstream);
    const outgoing = https.request(target, { method: request.method, headers, ca, rejectUnauthorized: true }, incoming => {
      const status = incoming.statusCode;
      if (status >= 300 && status < 400 && status !== 304) {
        incoming.destroy();
        failure(response, 502, 'UPSTREAM_REDIRECT');
        return;
      }
      const data = [];
      let length = 0;
      incoming.on('data', chunk => {
        length += chunk.length;
        if (length > RESPONSE_LIMIT) {
          failure(response, 502, 'UPSTREAM_RESPONSE_TOO_LARGE');
          incoming.destroy();
        } else data.push(chunk);
      });
      incoming.on('end', () => {
        if (response.writableEnded) return;
        response.writeHead(status, { ...selectHeaders(incoming.headers, responseHeaders),
          'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' }).end(Buffer.concat(data));
      });
      incoming.on('error', () => {
        if (!response.writableEnded && !response.destroyed) failure(response, 502, 'UPSTREAM_UNAVAILABLE');
      });
    });
    const timer = setTimeout(() => outgoing.destroy(new Error('Upstream timeout')), 7000);
    outgoing.once('close', () => clearTimeout(timer));
    outgoing.once('error', () => {
      if (!response.writableEnded && !response.destroyed) failure(response, 502, 'UPSTREAM_UNAVAILABLE');
    });
    response.once('close', () => outgoing.destroy());
    outgoing.end(Buffer.concat(chunks));
  };
}
