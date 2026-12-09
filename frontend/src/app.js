import { mountShop } from './shop.js';
import { element } from './views.js';

const screen = document.querySelector('#screen');
const navigation = document.querySelector('#navigation');
const notice = document.querySelector('#notice');

function notify(message, error = false) {
  notice.classList.toggle('error', error);
  notice.textContent = message;
}

const mode = await fetch('/__fixture/mode', { cache: 'no-store' })
  .then(response => response.ok ? response.text() : '').catch(() => '');

if (mode === 'catalog-scaffold') {
  mountShop({
    screen, navigation, notify, displayName: 'Dữ liệu kiểm thử', store: 'DEMO-STORE',
    request: async (path, options) => {
      const response = await fetch('/__fixture/catalog' + new URL(path, location.origin).search, options);
      if (!response.ok && response.status !== 304) throw Object.assign(new Error('Catalog fixture'), { status: response.status });
      return response;
    },
    onExpired() {},
  });
} else {
  screen.replaceChildren(element('h1', 'Danh mục sản phẩm'),
    element('p', 'Bản này cần cấu hình kiểm thử danh mục.'));
}
