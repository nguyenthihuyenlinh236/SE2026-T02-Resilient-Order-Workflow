const orders = {
  PENDING: 'Đơn hàng đang được xử lý',
  EXPIRING: 'Đang xử lý hết hạn',
  COMPENSATING: 'Đang xử lý các bước cần thiết',
  COMPENSATION_FAILED: 'Cần hỗ trợ để hoàn tất xử lý',
  CONFIRMED: 'Đơn hàng đã được xác nhận',
  FAILED: 'Không thể hoàn tất đơn hàng',
  EXPIRED: 'Đơn hàng đã hết hạn',
};

const payments = {
  NOT_STARTED: 'Chưa có kết quả thanh toán',
  IN_PROGRESS: 'Đang xử lý thanh toán',
  UNKNOWN: 'Chưa xác định được kết quả thanh toán. Vui lòng chờ.',
  FAILED: 'Lần thanh toán này không thành công',
  SUCCEEDED: 'Kết quả thanh toán đã được xác minh',
};

export function acceptedView(snapshot) {
  return { heading: 'Đã tiếp nhận yêu cầu', detail: 'Đơn hàng đang được xử lý.', orderId: snapshot.orderId };
}

export function orderView(snapshot) {
  return {
    heading: orders[snapshot.status] ?? 'Chưa tải được trạng thái đơn hàng',
    attempts: snapshot.attempts.map(attempt => ({
      label: payments[attempt.status] ?? 'Chưa xác minh được lần thanh toán',
      reason: attempt.reasonCode === 'PROVIDER_DECLINED' ? 'Bên thanh toán từ chối lần này.' : '',
    })),
    allowRetry: snapshot.canRetryPayment === true,
  };
}
