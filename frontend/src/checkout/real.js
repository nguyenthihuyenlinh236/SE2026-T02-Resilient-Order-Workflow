import { createCoordinator, validSnapshot } from './coordinator.js';
import { acceptedView, orderView } from './presentation.js';
import { button, element } from '../views.js';
import { displayPrice, total } from '../cart.js';

const identifier = value => typeof value === 'string' && /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(value);
const uuid = value => typeof value === 'string' && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(value);
const money = value => typeof value === 'string' && /^(0|[1-9]\d{0,11})(\.\d{1,2})?$/.test(value) && /[1-9]/.test(value);
const instant = value => typeof value === 'string' && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d+)?Z$/.test(value)
  && Number.isFinite(Date.parse(value));

export function validAdmission(body, trace) {
  return body?.status === 'PENDING' && identifier(body.orderId) && body.correlationId === trace
    && instant(body.createdAt) && instant(body.expireAt) && Date.parse(body.createdAt) < Date.parse(body.expireAt);
}

export function matchesOrder(order, { admission, storeId, lines }) {
  if (!validSnapshot(order, admission.orderId)
      || !['createdAt', 'expireAt', 'correlationId'].every(field => order[field] === admission[field])
      || order.storeId !== storeId || order.currency !== 'VND' || !money(order.totalAmount)
      || !Array.isArray(order.items) || order.items.length !== lines.length
      || !lines.every(line => order.items.some(item => item?.sku === line.sku && item.quantity === line.quantity
        && money(item.unitPrice) && money(item.lineTotal)))
      || typeof order.consentReference !== 'string' || !order.consentReference.trim()
      || !(order.retryReason === null || typeof order.retryReason === 'string')
      || !['NOT_CREATED', 'RESERVED', 'COMMITTED', 'RELEASED', 'REJECTED', 'UNKNOWN'].includes(order.reservationStatus)
      || !(order.obligationId === null || uuid(order.obligationId))
      || !(order.currentAttemptId === null || uuid(order.currentAttemptId))
      || !order.attempts.every(a => uuid(a.attemptId) && typeof a.retryable === 'boolean'
        && (a.paymentId === null || identifier(a.paymentId))
        && (a.reasonCode === null || a.reasonCode === 'PROVIDER_DECLINED'))) return false;
  const cents = value => {
    const [whole, fraction = ''] = value.split('.');
    return BigInt(whole + fraction.padEnd(2, '0'));
  };
  if (order.items.some(item => cents(item.unitPrice) * BigInt(item.quantity) !== cents(item.lineTotal))
      || order.items.reduce((sum, item) => sum + cents(item.lineTotal), 0n) !== cents(order.totalAmount)
      || new Set(order.attempts.map(a => a.attemptId)).size !== order.attempts.length) return false;
  return order.status !== 'CONFIRMED' || (!order.canRetryPayment && order.obligationId !== null
    && order.reservationStatus === 'COMMITTED'
    && order.attempts.some(a => a.attemptId === order.currentAttemptId && a.status === 'SUCCEEDED'));
}

const messages = {
  400: 'Dữ liệu đặt hàng không hợp lệ. Hãy kiểm tra lại giỏ hàng.',
  403: 'Không có quyền truy cập hoặc phiên không còn hợp lệ.',
  404: 'Không tìm thấy đơn hàng.',
  409: 'Mã yêu cầu đã được dùng với nội dung khác. Không gửi đơn mới.',
};

// Retain an unresolved operation in memory across reauthentication, scoped to /auth/me.
export function createRealCheckout({ principalId, csrf, request, pending, orders, screen, notify,
  onExpired, enter, back, accepted }) {
  let active = true;
  let busy = false;
  let current = orders.get(principalId);
  const flow = createCoordinator({
    pendingByPrincipal: pending, onExpired,
    async request(path, options) {
      const context = current;
      const create = options.method === 'POST';
      if (create && path !== '/api/v1/orders') throw new TypeError('Chỉ hỗ trợ tạo đơn hàng.');
      const headers = { ...options.headers, 'X-Correlation-Id': context.trace };
      const response = await request(path, { ...options, headers });
      if (!response.ok) return response;
      if (response.status !== (create ? 202 : 200)) throw new TypeError('Mã phản hồi không hợp lệ.');
      const body = await response.json();
      if (create ? !validAdmission(body, context.trace) : !matchesOrder(body, context)) {
        throw new TypeError('Không xác minh được phản hồi.');
      }
      return Response.json(body, { status: response.status });
    },
    onOrder: showOrder,
    onReadError(error) {
      flow.stopPolling();
      notify('');
      const panel = summary('Chưa xác minh được trạng thái', error.status === 403);
      panel.append(element('p', messages[error.status] ?? 'Lỗi kết nối hoặc dữ liệu không hợp lệ.', { role: 'alert' }),
        button('Tải lại trạng thái', resume), button('Về giỏ hàng', leave));
    },
  });
  flow.setSession({ principalId, csrf });

  function summary(title, hideDetails = false) {
    const panel = element('section', undefined, { class: 'state checkout' });
    panel.append(element('h1', title, { tabindex: '-1' }));
    screen.replaceChildren(panel);
    if (hideDetails) return panel;
    panel.append(element('p', 'Cửa hàng ' + current.storeId));
    if (current.admission) panel.append(element('p', 'Mã đơn ' + current.admission.orderId));
    for (const line of current.lines) {
      panel.append(element('p', line.name + ' × ' + line.quantity + ' · ' + displayPrice(total([line]), current.currency)));
    }
    panel.append(element('p', 'Tổng tham khảo ' + displayPrice(total(current.lines), current.currency)));
    return panel;
  }

  function leave() {
    flow.stopPolling();
    notify('');
    back();
  }

  function showOrder(order) {
    const view = orderView(order);
    const focused = screen.contains(document.activeElement);
    const panel = summary(view.heading);
    panel.append(element('p', order.status + ' · Tổng đơn ' + displayPrice(order.totalAmount, order.currency), { class: 'price' }));
    for (const attempt of view.attempts) panel.append(element('p', attempt.label + ' ' + attempt.reason));
    if (view.allowRetry) panel.append(element('p', 'Đơn đủ điều kiện thử lại thanh toán. Chức năng này chưa mở.'));
    panel.append(button('Về giỏ hàng', leave));
    if (focused) panel.querySelector('button').focus();
    panel.querySelector('h1').setAttribute('aria-live', 'polite');
  }

  function resume() {
    enter();
    if (flow.pending()) return uncertain(current.error);
    summary('Đang tải trạng thái…', true);
    flow.poll(current.admission.orderId);
  }

  function received() {
    const view = acceptedView(current.admission);
    const panel = summary(view.heading);
    panel.append(element('p', 'PENDING · ' + view.detail, { role: 'status' }));
    flow.poll(view.orderId);
  }

  function uncertain(status) {
    const panel = summary('Chưa xác nhận được yêu cầu', status === 403);
    panel.append(element('p', messages[status] ?? 'Chưa nhận được phản hồi hợp lệ. Đơn có thể đã được tạo.', { role: 'alert' }));
    if (status === 409) {
      panel.append(button('Bỏ yêu cầu xung đột và sửa giỏ hàng', () => {
        pending.delete(principalId);
        orders.delete(principalId);
        current = undefined;
        leave();
      }));
    } else {
      panel.append(button('Gửi lại cùng yêu cầu', () => submit(true), 'primary'));
    }
  }

  async function submit(retry) {
    if (busy || !active) return;
    busy = true;
    enter();
    summary('Đang gửi yêu cầu…', retry && current.error === 403);
    const result = await (retry ? flow.retryPending() : flow.create({ ...current, consent: true }));
    busy = false;
    if (!active) return;
    if (result?.kind === 'accepted') {
      current.admission = result.body;
      accepted(current.storeId);
      received();
    } else if (flow.pending()) {
      current.error = result?.kind === 'conflict' ? 409 : result?.status;
      uncertain(current.error);
    } else {
      orders.delete(principalId);
      current = undefined;
      leave();
      notify(messages[400], true);
    }
  }

  function addConsent(content, draft) {
    const box = element('input', undefined, { type: 'checkbox', required: '', id: 'consent' });
    const label = element('label', undefined, { class: 'consent' });
    label.append(box, 'Tôi đồng ý thanh toán bằng số dư mô phỏng (MOCK_BALANCE).');
    const send = button('Đặt hàng', () => {
      if (box.disabled || !box.checked || busy || !send.isConnected) return;
      send.disabled = true;
      current = { ...draft, trace: crypto.randomUUID() };
      orders.set(principalId, current);
      void submit(false);
    }, 'primary');
    send.disabled = true;
    box.onchange = () => { send.disabled = !box.checked; };
    if (draft.lines.length > 100 || draft.lines.some(line => !line.availableForOrder)) {
      box.disabled = true;
      content.append(element('p', 'Kiểm tra sản phẩm và giới hạn 100 mặt hàng trước khi đặt.', { role: 'alert' }));
    }
    content.querySelector('.grid').addEventListener('input', () => {
      box.checked = false;
      box.disabled = send.disabled = true;
      notify('Hãy cập nhật số lượng trước khi xác nhận lại.', true);
    });
    const summary = content.querySelector('.summary');
    summary.prepend(element('p', 'Cửa hàng ' + draft.storeId));
    summary.append(label, send);
  }

  return { addConsent, resume, hasPending: flow.pending, hasOrder: () => !!current?.admission,
    dispose() { active = false; flow.setSession(undefined); } };
}
