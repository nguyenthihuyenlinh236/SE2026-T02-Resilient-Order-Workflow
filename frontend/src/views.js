import { displayPrice, quantity, total } from './cart.js';

export function element(tag, label, attributes = {}) {
  const node = document.createElement(tag);
  if (label !== undefined) node.textContent = label;
  for (const [name, value] of Object.entries(attributes)) node.setAttribute(name, value);
  return node;
}

export function button(label, action, className) {
  const node = element('button', label, { type: 'button' });
  if (className) node.className = className;
  node.addEventListener('click', action);
  return node;
}

function quantityControl(item, value, actionLabel, action, disabled) {
  const controls = element('form', undefined, { class: 'controls', novalidate: '' });
  const field = element('input', undefined, { inputmode: 'numeric', value, 'aria-label': 'Số lượng ' + item.name });
  field.disabled = disabled;
  const submit = element('button', actionLabel, { type: 'submit', class: 'primary' });
  submit.disabled = disabled;
  const feedback = element('span', '', { class: 'error', role: 'alert' });
  field.addEventListener('input', () => {
    feedback.textContent = '';
    field.removeAttribute('aria-invalid');
  });
  controls.addEventListener('submit', event => {
    event.preventDefault();
    try {
      action(quantity(field.value));
      feedback.textContent = '';
      field.removeAttribute('aria-invalid');
    } catch (error) {
      if (!(error instanceof RangeError)) throw error;
      feedback.textContent = error.message;
      field.setAttribute('aria-invalid', 'true');
      field.focus();
    }
  });
  controls.append(element('label', 'Số lượng '), submit, feedback);
  controls.firstChild.append(field);
  return controls;
}

function itemCard(item, currency) {
  const card = element('article', undefined, { class: 'card' });
  card.append(element('h2', item.name), element('p', 'SKU ' + item.sku),
    element('p', item.availableForOrder ? 'Có thể đặt' : 'Hiện không thể đặt'),
    element('p', displayPrice(item.unitPrice, currency), { class: 'price' }));
  return card;
}

export function catalogView({ storeId, catalog, status, message, selectStore, reload, add }) {
  const content = element('section');
  const form = element('form', undefined, { class: 'store' });
  const store = element('input', undefined, { id: 'store', name: 'storeId', value: storeId, required: '', maxlength: '100' });
  form.append(element('label', 'Cửa hàng', { for: 'store' }), store, element('button', 'Xem cửa hàng'));
  form.addEventListener('submit', event => {
    event.preventDefault();
    selectStore(store.value);
  });
  content.append(element('h1', 'Danh mục sản phẩm', { tabindex: '-1' }),
    element('p', 'Giá chỉ mang tính tham khảo.'), form);
  if (status === 'loading') {
    content.append(element('p', 'Đang tải danh mục…', { class: 'state', role: 'status' }));
  } else if (status === 'error') {
    const panel = element('div', undefined, { class: 'state' });
    panel.append(element('p', message, { role: 'alert' }), button('Tải lại', reload));
    content.append(panel);
  } else if (catalog && !catalog.items.length) {
    content.append(element('p', 'Cửa hàng chưa có sản phẩm.', { class: 'state', role: 'status' }));
  } else if (catalog) {
    const grid = element('div', undefined, { class: 'grid' });
    for (const item of catalog.items) {
      const card = itemCard(item, catalog.currency);
      card.append(quantityControl(item, '1', 'Thêm vào giỏ', count => add(item, count), !item.availableForOrder));
      grid.append(card);
    }
    content.append(grid);
  }
  return content;
}

export function cartView({ lines, currency, back, update, remove }) {
  const content = element('section');
  content.append(element('h1', 'Giỏ hàng', { tabindex: '-1' }), button('Tiếp tục mua', back));
  if (!lines.length) {
    content.append(element('p', 'Giỏ hàng của cửa hàng này đang trống.', { role: 'status' }));
    return content;
  }
  const grid = element('div', undefined, { class: 'grid' });
  for (const line of lines) {
    const card = itemCard(line, currency);
    card.append(element('p', 'Tạm tính: ' + displayPrice(total([line]), currency)),
      quantityControl(line, String(line.quantity), 'Cập nhật', count => update(line, count), !line.availableForOrder),
      button('Xóa ' + line.name, () => remove(line)));
    grid.append(card);
  }
  const summary = element('aside', undefined, { class: 'summary' });
  summary.append(element('h2', 'Tổng tham khảo: ' + displayPrice(total(lines), currency)),
    element('p', 'Order Service xác nhận giá và số lượng khi đặt hàng.'));
  content.append(grid, summary);
  return content;
}
