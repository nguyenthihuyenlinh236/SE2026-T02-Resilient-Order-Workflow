import { mountShop } from './shop.js';
import { createSession } from './auth.js';
import { button, element } from './views.js';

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
  const { showMockCheckout } = await import('./checkout/mock-view.js');
  mountShop({
    screen, navigation, notify, displayName: 'Dữ liệu kiểm thử', store: 'DEMO-STORE',
    request: async (path, options) => {
      const response = await fetch('/__fixture/catalog' + new URL(path, location.origin).search, options);
      if (!response.ok && response.status !== 304) throw Object.assign(new Error('Catalog fixture'), { status: response.status });
      return response;
    },
    onExpired() {},
    openCheckout: options => showMockCheckout({ screen, ...options }),
  });
} else {
  startSession();
}

function startSession() {
  const session = createSession();
  const pending = new Map();
  const orders = new Map();
  let disposeShop;
  let generation = 0;

  function reset() {
    generation++;
    disposeShop?.();
    disposeShop = undefined;
    session.clear();
    navigation.replaceChildren();
    screen.replaceChildren();
    notify('');
    return generation;
  }

  function showPrincipal(principal) {
    disposeShop?.();
    const customer = principal.roles.includes('CUSTOMER');
    disposeShop = mountShop({ screen, navigation, notify, request: session.request,
      checkout: customer ? { ...session.checkout(principal), pending, orders } : undefined,
      displayName: principal.displayName, store: 'DEMO-STORE', logout,
      onExpired: () => void openLogin('Phiên đã hết hạn. Vui lòng đăng nhập lại.'),
    });
  }

  function messageFor(error) {
    if (error.status === 401) return 'Không đăng nhập được. Kiểm tra thông tin rồi thử lại.';
    if (error.status === 403 && ['CSRF_REQUIRED', 'INVALID_CSRF_TOKEN', 'CSRF_INVALID'].includes(error.code)) {
      return 'Không xác minh được yêu cầu. Hãy tải lại biểu mẫu trước khi thử lại.';
    }
    if (error.status === 403) return 'Yêu cầu bị từ chối. Bạn có thể tải lại biểu mẫu và thử lại.';
    if (error.status === 429) return 'Quá nhiều yêu cầu. Vui lòng thử lại sau.';
    return 'Không thể kết nối hoặc xác minh phiên. Vui lòng thử lại.';
  }

  async function openLogin(message = '', restore = false) {
    const current = reset();
    const panel = element('section', undefined, { class: 'auth' });
    const title = element('h1', 'Đăng nhập', { tabindex: '-1' });
    panel.append(title, element('p', 'Đang chuẩn bị đăng nhập…', { role: 'status' }));
    screen.replaceChildren(panel);
    title.focus();
    if (message) notify(message, true);
    try {
      await session.bootstrap();
      if (restore) {
        try {
          const principal = await session.me();
          if (current === generation) showPrincipal(principal);
          return;
        } catch (error) {
          if (error.status !== 401 && error.status !== 403) throw error;
          if (error.status === 403 && current === generation) notify('Tài khoản này không có quyền truy cập.', true);
        }
      }
    } catch (error) {
      if (current !== generation) return;
      panel.replaceChildren(title, button('Thử lại', () => void openLogin('', restore)));
      notify(messageFor(error), true);
      return;
    }
    if (current !== generation) return;
    const form = element('form');
    const name = element('input', undefined, { id: 'username', required: '', autocomplete: 'username' });
    const password = element('input', undefined, { id: 'password', type: 'password', required: '',
      autocomplete: 'current-password' });
    const submit = element('button', 'Đăng nhập', { type: 'submit', class: 'primary' });
    form.append(element('label', 'Tên đăng nhập', { for: 'username' }), name,
      element('label', 'Mật khẩu', { for: 'password' }), password, submit);
    panel.replaceChildren(title, form);
    name.focus();
    form.addEventListener('submit', async event => {
      event.preventDefault();
      if (submit.disabled) return;
      submit.disabled = true;
      notify('Đang đăng nhập…');
      try {
        const pending = session.login(name.value, password.value);
        password.value = '';
        const principal = await pending;
        if (current === generation) {
          notify('');
          showPrincipal(principal);
        }
      } catch (error) {
        if (current === generation) await openLogin(messageFor(error));
      }
    });
  }

  async function logout() {
    generation++;
    disposeShop?.();
    disposeShop = undefined;
    navigation.replaceChildren();
    screen.replaceChildren(element('h1', 'Đang đăng xuất…'));
    try {
      await session.logout();
      await openLogin('Đã đăng xuất.');
    } catch (error) {
      await openLogin(error.status === 401 ? 'Phiên đã kết thúc.' : 'Chưa xác nhận được đăng xuất. ' + messageFor(error));
    }
  }

  void openLogin('', true);
}
