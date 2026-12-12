import { createCart } from './cart.js';
import { createCatalog, validStore } from './catalog.js';
import { button, cartView, catalogView, element } from './views.js';

export function mountShop({ screen, navigation, notify, request, displayName, store, logout, onExpired, openCheckout }) {
  const cart = createCart();
  const client = createCatalog(request);
  const currencies = new Map();
  let storeId = store;
  let catalog;
  let status = 'idle';
  let message = '';
  let view = 'catalog';
  let controller;
  let active = true;

  function nav() {
    const toggle = button(view === 'cart' ? 'Danh mục' : 'Giỏ hàng (' + cart.list(storeId).length + ')', () => {
      view = view === 'cart' ? 'catalog' : 'cart';
      render(true);
    });
    navigation.replaceChildren(element('span', displayName), toggle);
    if (logout) navigation.append(button('Đăng xuất', logout));
  }

  function render(focus = false) {
    if (!active) return;
    nav();
    const content = view === 'catalog'
      ? catalogView({ storeId, catalog, status, message, reload: () => load(storeId), selectStore: load,
        add(item, count) {
          cart.add(storeId, item, count);
          notify('Đã thêm ' + item.name + ' vào giỏ hàng.');
          nav();
        },
      })
      : cartView({
        lines: cart.list(storeId), currency: currencies.get(storeId) ?? 'VND',
        back() { view = 'catalog'; render(true); },
        update(line, count) {
          cart.set(storeId, line, count);
          render(true);
          notify('Đã cập nhật số lượng.');
        },
        remove(line) {
          cart.remove(storeId, line.sku);
          render(true);
          notify('Đã xóa sản phẩm.');
        },
      });
    if (view === 'cart' && openCheckout && cart.list(storeId).length) {
      const lines = cart.list(storeId);
      const checkout = button('Xem checkout mẫu', () => openCheckout({
        lines, storeId, currency: currencies.get(storeId) ?? 'VND', back: () => render(true),
      }));
      checkout.disabled = lines.some(line => !line.availableForOrder);
      content.append(checkout);
    }
    screen.replaceChildren(content);
    if (focus) content.querySelector('h1').focus();
  }

  async function load(value, focus = true) {
    if (!validStore(value)) {
      notify('Nhập mã cửa hàng hợp lệ.', true);
      return;
    }
    controller?.abort();
    const next = new AbortController();
    controller = next;
    storeId = value;
    status = 'loading';
    catalog = undefined;
    notify('');
    render(focus);
    try {
      const data = await client.load(value, next.signal);
      if (!active || next.signal.aborted) return;
      catalog = data;
      currencies.set(value, data.currency);
      cart.reconcile(value, data.items);
      status = 'ready';
    } catch (error) {
      if (!active || next.signal.aborted) return;
      if (error.status === 401) {
        onExpired();
        return;
      }
      status = 'error';
      message = {
        400: 'Mã cửa hàng không hợp lệ.',
        403: 'Bạn không có quyền xem danh mục này.',
        404: 'Không tìm thấy danh mục của cửa hàng này.',
        429: 'Quá nhiều yêu cầu. Vui lòng thử lại sau.',
      }[error.status] ?? 'Không tải được danh mục. Kiểm tra kết nối rồi thử lại.';
    }
    render();
  }

  void load(storeId);
  return () => {
    active = false;
    controller?.abort();
    cart.clear();
    client.clear();
  };
}
