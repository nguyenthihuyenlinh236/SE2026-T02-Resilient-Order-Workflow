import { createCoordinator } from './coordinator.js';
import { acceptedView, orderView } from './presentation.js';
import { button, element } from '../views.js';
import { displayPrice, total } from '../cart.js';

let demo;

export async function showMockCheckout({ screen, lines, storeId, currency, back }) {
  const previous = screen.firstElementChild;
  const panel = element('section');
  const heading = element('h1', 'Xác nhận đơn hàng', { tabindex: '-1' });
  const form = element('form', undefined, { class: 'auth' });
  const notice = element('p', 'Mô phỏng giao diện. Không gửi yêu cầu tới backend thật.', { role: 'status' });
  const details = element('article', undefined, { class: 'state', 'aria-live': 'polite', hidden: '' });
  const fixture = await import('/__fixture/checkout.js');
  if (screen.firstElementChild !== previous) return;
  if (!demo) {
    const mock = fixture.createCheckoutMock();
    demo = { mock, listeners: undefined, acceptedOrder: undefined };
    demo.coordinator = createCoordinator({ request: mock.request,
      onOrder: order => demo.listeners?.order(order),
      onExpired: () => demo.listeners?.expired(),
      onReadError: () => demo.listeners?.readError(),
    });
  }
  const { mock, coordinator } = demo;
  const listeners = {
    order: showOrder,
    expired() {
      details.hidden = true;
      details.replaceChildren();
      notice.textContent = 'Phiên mô phỏng đã hết hạn.';
      submit.disabled = true;
    },
    readError() {
      notice.textContent = 'Không tải được đơn mẫu. Vui lòng thử lại.';
      details.hidden = true;
      details.replaceChildren();
    },
  };
  demo.listeners = listeners;
  coordinator.setSession({ principalId: 'fixture-customer', csrf: 'fixture-only' });
  let orderId = demo.acceptedOrder;
  let busy = false;
  let canSendCreate = !orderId;
  const consent = element('input', undefined, { id: 'mock-consent', type: 'checkbox', required: '' });
  const submit = element('button', 'Xác nhận đặt hàng', { type: 'submit', disabled: '' });
  const method = element('select', undefined, { id: 'mock-payment-method' });
  method.append(element('option', 'Số dư mô phỏng', { value: 'MOCK_BALANCE' }));
  const lose = element('input', undefined, { id: 'mock-lost-response', type: 'checkbox' });
  const retry = button('Gửi lại yêu cầu chưa rõ kết quả', () => void dispatch(() => coordinator.retryPending()));
  retry.hidden = true;
  function sync() {
    submit.disabled = busy || !consent.checked || !canSendCreate || coordinator.pending();
    retry.hidden = !coordinator.pending();
    retry.disabled = busy;
  }
  async function dispatch(action) {
    if (busy || !panel.isConnected) return;
    busy = true;
    sync();
    try {
      if (lose.checked) {
        mock.loseNextResponse();
        lose.checked = false;
      }
      const result = await action();
      if (!panel.isConnected || !result) return;
      if (result.kind === 'accepted') {
        if (result.operation === 'create') canSendCreate = false;
        orderId = result.body.orderId;
        demo.acceptedOrder = orderId;
        notice.textContent = 'Đã tiếp nhận yêu cầu. Đơn hàng đang được xử lý.';
        details.hidden = false;
        details.replaceChildren(element('h2', 'Đã tiếp nhận yêu cầu'), element('p', orderId),
          button('Theo dõi đơn hàng', () => coordinator.poll(orderId)));
      } else if (result.kind === 'uncertain' || result.kind === 'conflict') {
        notice.textContent = 'Chưa xác định được kết quả. Bạn có thể gửi lại cùng yêu cầu.';
      } else if (result.kind === 'refresh') {
        notice.textContent = 'Đã kiểm tra lại trạng thái đơn mẫu.';
      } else {
        notice.textContent = 'Yêu cầu mẫu bị từ chối.';
      }
    } finally {
      busy = false;
      if (panel.isConnected) sync();
    }
  }

  function showOrder(order) {
    if (!panel.isConnected) return;
    const view = orderView(order);
    details.hidden = false;
    details.replaceChildren(element('h2', view.heading), element('p', order.orderId),
      element('p', 'Tổng trong snapshot mẫu: ' + displayPrice(order.totalAmount, order.currency)));
    for (const attempt of view.attempts) {
      details.append(element('p', attempt.label));
      if (attempt.reason) details.append(element('p', attempt.reason));
    }
    if (view.allowRetry && !coordinator.pending() && !busy) details.append(button('Thử thanh toán lại',
      () => void dispatch(() => coordinator.retryPayment(order.orderId))));
  }

  function leave() {
    observer.disconnect();
    if (demo.listeners === listeners) {
      demo.listeners = undefined;
      coordinator.setSession(undefined);
    }
  }

  const observer = new MutationObserver(() => { if (!panel.isConnected) leave(); });
  form.append(element('label', 'Phương thức thanh toán', { for: method.id }), method,
    element('label', 'Tôi đồng ý thanh toán cho đơn hàng này', { for: consent.id }), consent, submit);
  form.append(element('label', 'Mô phỏng mất phản hồi ở yêu cầu kế tiếp', { for: lose.id }), lose);
  consent.addEventListener('change', sync);
  form.addEventListener('submit', event => {
    event.preventDefault();
    if (!submit.disabled) void dispatch(() => coordinator.create({ storeId, lines, consent: consent.checked }));
  });
  panel.append(heading, button('Quay lại giỏ', () => { leave(); back(); }), notice, element('p', 'Cửa hàng: ' + storeId));
  const items = element('ul');
  for (const line of lines) items.append(element('li', line.name + ' × ' + line.quantity));
  panel.append(items, element('p', 'Tổng tham khảo: ' + displayPrice(total(lines), currency)), form,
    retry, details, button('Xem tình huống mẫu', () => { leave(); void showScenario(screen, back); }));
  const scenario = element('select', undefined, { id: 'fixture-order-state' });
  for (const [value, name] of Object.entries({ unknown: 'Chưa rõ thanh toán', retry: 'Cho phép thử lại',
    confirmed: 'Đã xác nhận', compensating: 'Đang bù trừ', expiring: 'Đang xử lý hết hạn',
    expired: 'Đã hết hạn', failed: 'Không thể hoàn tất' })) {
    scenario.append(element('option', name, { value }));
  }
  scenario.addEventListener('change', () => {
    mock.scenario(scenario.value);
    if (orderId) coordinator.poll(orderId);
  });
  panel.append(element('label', 'Tình huống theo dõi mẫu', { for: scenario.id }), scenario);
  screen.replaceChildren(panel);
  observer.observe(screen, { childList: true });
  if (orderId) {
    details.hidden = false;
    details.append(element('p', 'Đã tiếp nhận yêu cầu.'), button('Theo dõi đơn hàng', () => coordinator.poll(orderId)));
  }
  sync();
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
    confirmed: 'Đã xác nhận', compensating: 'Đang bù trừ', expiring: 'Đang xử lý hết hạn', expired: 'Đã hết hạn', failed: 'Không thể hoàn tất' };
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
