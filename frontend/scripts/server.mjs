import http from 'node:http';
import https from 'node:https';
import { createProxy } from './proxy.mjs';
import { readFile } from 'node:fs/promises';

const mode = process.env.FRONTEND_MODE;
if (mode !== 'mock' && mode !== 'real') throw new Error('Set FRONTEND_MODE to mock or real.');
const proxy = mode === 'real' ? createProxy(process.env) : undefined;
const root = new URL(mode === 'mock' ? '../' : '../dist/', import.meta.url);

const fixtures = mode === 'mock' ? JSON.parse(await readFile(new URL('../mock/catalog.json', import.meta.url))) : null;
const files = new Map([
  ['/', ['index.html', 'text/html; charset=utf-8']],
  ['/styles.css', ['styles.css', 'text/css; charset=utf-8']],
  ...['app', 'auth', 'cart', 'catalog', 'shop', 'views'].map(name => ['/src/' + name + '.js',
    ['src/' + name + '.js', 'text/javascript; charset=utf-8']]),
]);

if (mode === 'mock') {
  for (const path of ['src/checkout/mock-view.js', 'src/checkout/presentation.js', 'src/checkout/coordinator.js']) {
    files.set('/' + path, [path, 'text/javascript; charset=utf-8']);
  }
  files.set('/__fixture/checkout.js', ['mock/checkout.js', 'text/javascript; charset=utf-8']);
}

const handle = async (request, response) => {
  if (mode === 'real' && request.url.startsWith('/api/')) {
    await proxy(request, response);
    return;
  }
  if (request.method !== 'GET') {
    response.writeHead(405).end();
    return;
  }
  let url;
  try {
    url = new URL(request.url, 'http://localhost');
  } catch {
    response.writeHead(400).end();
    return;
  }
  if (mode === 'mock' && url.pathname === '/__fixture/mode') {
    response.writeHead(200, { 'Cache-Control': 'no-store' }).end('catalog-scaffold');
    return;
  }
  if (mode === 'mock' && url.pathname === '/__fixture/catalog') {
    const storeId = url.searchParams.get('storeId');
    const item = Object.hasOwn(fixtures, storeId) ? fixtures[storeId] : undefined;
    if (!item) {
      response.writeHead(404).end();
      return;
    }
    const etag = '"' + item.priceVersion + '"';
    if (request.headers['if-none-match'] === etag) {
      response.writeHead(304, { ETag: etag }).end();
      return;
    }
    response.writeHead(200, { 'Content-Type': 'application/json', ETag: etag }).end(JSON.stringify(item));
    return;
  }
  const entry = files.get(url.pathname);
  if (!entry) {
    response.writeHead(404).end();
    return;
  }
  try {
    const body = await readFile(new URL(entry[0], root));
    response.writeHead(200, { 'Content-Type': entry[1], 'X-Content-Type-Options': 'nosniff' }).end(body);
  } catch {
    response.writeHead(500).end();
  }
};
const server = mode === 'real'
  ? https.createServer({ key: await readFile(process.env.FRONTEND_TLS_KEY),
    cert: await readFile(process.env.FRONTEND_TLS_CERT), requestTimeout: 10000 }, handle)
  : http.createServer(handle);
server.listen(Number(process.env.PORT ?? (mode === 'real' ? new URL(process.env.FRONTEND_ORIGIN).port || 443 : 3000)),
  '127.0.0.1');
