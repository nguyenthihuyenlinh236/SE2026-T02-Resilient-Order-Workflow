export function validStore(value) {
  return /^[A-Za-z0-9][A-Za-z0-9_-]{0,99}$/.test(value);
}

export function parseCatalog(data, storeId) {
  const validPrice = price => typeof price === 'string'
    && /^(0|[1-9][0-9]{0,11})(\.[0-9]{1,2})?$/.test(price) && /[1-9]/.test(price);
  const skus = new Set();
  if (data?.storeId !== storeId || data.currency !== 'VND'
      || typeof data.priceVersion !== 'string' || !data.priceVersion.trim()
      || !Array.isArray(data.items)
      || data.items.some(item => {
        if (!item || typeof item.sku !== 'string' || !item.sku.trim() || skus.has(item.sku)
            || typeof item.name !== 'string' || !item.name.trim() || !validPrice(item.unitPrice)
            || typeof item.availableForOrder !== 'boolean') return true;
        skus.add(item.sku);
        return false;
      })) {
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
      if (signal?.aborted) throw signal.reason;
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
