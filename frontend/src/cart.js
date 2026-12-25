export const MAX_QUANTITY = 2147483647;

export function quantity(value) {
  if (!/^[0-9]+$/.test(String(value)) || !Number.isSafeInteger(Number(value))
      || Number(value) < 1 || Number(value) > MAX_QUANTITY) {
    throw new RangeError('Nhập số nguyên từ 1 đến 2.147.483.647.');
  }
  return Number(value);
}

export function createCart() {
  const stores = new Map();

  function lines(storeId) {
    if (!stores.has(storeId)) stores.set(storeId, new Map());
    return stores.get(storeId);
  }

  return {
    list: storeId => [...lines(storeId).values()],
    set(storeId, item, count) {
      lines(storeId).set(item.sku, { ...item, quantity: quantity(count) });
    },
    add(storeId, item, count) {
      if (!item.availableForOrder) throw new RangeError('Sản phẩm hiện không thể đặt.');
      this.set(storeId, item, (lines(storeId).get(item.sku)?.quantity ?? 0) + quantity(count));
    },
    remove: (storeId, sku) => lines(storeId).delete(sku),
    reconcile(storeId, items) {
      const current = new Map(items.map(item => [item.sku, item]));
      for (const line of lines(storeId).values()) {
        const updated = current.get(line.sku);
        this.set(storeId, updated ?? { ...line, availableForOrder: false }, line.quantity);
      }
    },
    clear: () => stores.clear(),
  };
}

export function total(lines) {
  const amounts = lines.map(line => {
    const price = String(line.unitPrice);
    if (!/^\d+(\.\d+)?$/.test(price)) throw new TypeError('Giá hiển thị không hợp lệ.');
    const [whole, fraction = ''] = price.split('.');
    return [BigInt(whole + fraction) * BigInt(line.quantity), fraction.length];
  });
  const scale = Math.max(0, ...amounts.map(([, places]) => places));
  const sum = amounts.reduce((value, [price, places]) => value + price * 10n ** BigInt(scale - places), 0n);
  const digits = String(sum).padStart(scale + 1, '0');
  return scale ? digits.slice(0, -scale) + '.' + digits.slice(-scale) : digits;
}

export function displayPrice(decimal, currency) {
  const [whole, fraction] = decimal.split('.');
  const grouped = new Intl.NumberFormat('vi-VN').format(BigInt(whole));
  return grouped + (fraction ? ',' + fraction : '') + ' ' + currency;
}
