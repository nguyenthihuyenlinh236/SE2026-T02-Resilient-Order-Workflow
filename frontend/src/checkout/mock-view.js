import { acceptedView, orderView } from './presentation.js';
import { button, element } from '../views.js';
import { displayPrice, total } from '../cart.js';

export function showMockCheckout({ screen, lines, storeId, currency, back }) {
  const panel = element('section');
  const heading = element('h1', 'Xác nhận đơn hàng', { tabindex: '-1' });
  const form = element('form', undefined, { class: 'auth' });
  const consent = element('input', undefined, { id: 'mock-consent', type: 'checkbox', required: '' });
  const submit = element('button', 'Xác nhận đặt hàng', { type: 'submit', disabled: '' });
  const method = element('select', undefined, { id: 'mock-payment-method' });
  method.append(element('option', 'Số dư mô phỏng', { value: 'MOCK_BALANCE' }));
  const notice = element('p', 'Mô phỏng giao diện. Chưa gửi yêu cầu đặt hàng.', { role: 'status' });
  form.append(element('label', 'Phương thức thanh toán', { for: method.id }), method,
    element('label', 'Tôi đồng ý thanh toán cho đơn hàng này', { for: consent.id }), consent, submit);
  form.addEventListener('submit', event => event.preventDefault());
  panel.append(heading, button('Quay lại giỏ', back), notice, element('p', 'Cửa hàng: ' + storeId));
  const items = element('ul');
  for (const line of lines) items.append(element('li', line.name + ' × ' + line.quantity));
  panel.append(items, element('p', 'Tổng tham khảo: ' + displayPrice(total(lines), currency)), form,
    button('Xem tình huống mẫu', () => void showScenario(screen, back)));
  screen.replaceChildren(panel);
  heading.focus();
}

async function showScenario(screen, back) {
  const section = element('section');
  screen.replaceChildren(section);
  const { accepted, checkoutFixture } = await import('/__fixture/checkout.js');
  if (!section.isConnected) return;
  const label = element('label', 'Tình huống mẫu', { for: 'checkout-scenario' });
  const switcher = element('select', undefined, { id: 'checkout-scenario' });
  const scenarios = { accepted: 'Đã tiếp nhận', unknown: 'Chưa rõ thanh toán', retry: 'Cho phép thử lại',
    confirmed: 'Đã xác nhận', expiring: 'Đang xử lý hết hạn', expired: 'Đã hết hạn', failed: 'Không thể hoàn tất' };
  for (const [value, name] of Object.entries(scenarios)) switcher.append(element('option', name, { value }));
  const result = element('article', undefined, { class: 'state', 'aria-live': 'polite' });
  function render() {
    if (switcher.value === 'accepted') {
      const view = acceptedView(accepted);
      result.replaceChildren(element('h2', view.heading), element('p', view.orderId), element('p', view.detail));
      return;
    }
    const snapshot = checkoutFixture[switcher.value];
    const view = orderView(snapshot);
    result.replaceChildren(element('h2', view.heading), element('p', snapshot.orderId));
    for (const attempt of view.attempts) {
      result.append(element('p', attempt.label));
      if (attempt.reason) result.append(element('p', attempt.reason));
    }
    if (view.allowRetry) result.append(element('button', 'Thử thanh toán lại', { disabled: '' }));
  }
  switcher.addEventListener('change', render);
  section.append(element('h1', 'Trạng thái đơn mẫu', { tabindex: '-1' }), button('Quay lại giỏ', back), label, switcher, result);
  render();
  section.querySelector('h1').focus();
}
