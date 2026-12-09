import http from 'node:http';
import { readFile } from 'node:fs/promises';

if (process.env.FRONTEND_MODE !== 'mock') {
  throw new Error('Set FRONTEND_MODE=mock to start the local catalog scaffold.');
}

const fixtures = JSON.parse(await readFile(new URL('../mock/catalog.json', import.meta.url)));
const files = new Map([
  ['/', ['index.html', 'text/html; charset=utf-8']],
  ['/styles.css', ['styles.css', 'text/css; charset=utf-8']],
  ...['app', 'cart', 'catalog', 'shop', 'views'].map(name => ['/src/' + name + '.js',
    ['src/' + name + '.js', 'text/javascript; charset=utf-8']]),
]);

http.createServer(async (request, response) => {
  if (request.method !== 'GET') {
    response.writeHead(405).end();
    return;
  }
  const url = new URL(request.url, 'http://localhost');
  if (url.pathname === '/__fixture/mode') {
    response.writeHead(200, { 'Cache-Control': 'no-store' }).end('catalog-scaffold');
    return;
  }
  if (url.pathname === '/__fixture/catalog') {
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
    const body = await readFile(new URL('../' + entry[0], import.meta.url));
    response.writeHead(200, { 'Content-Type': entry[1], 'X-Content-Type-Options': 'nosniff' }).end(body);
  } catch {
    response.writeHead(500).end();
  }
}).listen(Number(process.env.PORT ?? 3000), '127.0.0.1');
