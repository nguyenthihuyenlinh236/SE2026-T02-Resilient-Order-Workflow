export function validStore(value) {
  return /^[A-Za-z0-9][A-Za-z0-9_-]{0,99}$/.test(value);
}

export function parseCatalog(data, storeId) {
  if (data?.storeId !== storeId || !/^[A-Z]{3}$/.test(data.currency) || !data.priceVersion
      || !Array.isArray(data.items)
      || data.items.some(item => typeof item.sku !== 'string' || typeof item.name !== 'string'
        || typeof item.unitPrice !== 'string' || !/^\d+(\.\d+)?$/.test(item.unitPrice)
        || typeof item.availableForOrder !== 'boolean')) {
    throw new TypeError('Danh mục trả về không đúng định dạng.');
  }
  return data;
}

export function createCatalog(request) {
  const cache = new Map();

  return {
    async load(storeId, signal) {
      if (!validStore(storeId)) throw new RangeError('Nhập mã cửa hàng hợp lệ.');
      const prior = cache.get(storeId);
      const response = await request('/api/v1/catalog/items?' + new URLSearchParams({ storeId }), {
        signal, headers: prior ? { 'If-None-Match': prior.etag } : {},
      });
      if (response.status === 304 && prior) return prior.data;
      const data = parseCatalog(await response.json(), storeId);
      if (signal?.aborted) throw signal.reason;
      const etag = response.headers.get('etag');
      if (etag) cache.set(storeId, { data, etag });
      else cache.delete(storeId);
      return data;
    },
    clear: () => cache.clear(),
  };
}
