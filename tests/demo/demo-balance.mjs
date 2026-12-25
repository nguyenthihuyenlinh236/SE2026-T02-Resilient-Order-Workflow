import assert from 'node:assert/strict';

export function formatBalance(data) {
  assert.ok(data && typeof data === 'object');
  assert.deepEqual(Object.keys(data).sort(), ['amount', 'currency']);
  assert.equal(data.currency, 'VND');
  assert.equal(typeof data.amount, 'string');
  assert.match(data.amount, /^(0|[1-9]\d{0,15})\.\d{2}$/);

  const [whole, fraction] = data.amount.split('.');
  const formatted = whole.replace(/\B(?=(\d{3})+(?!\d))/g, '.');

  return `${formatted},${fraction} VND`;
}

export function renderBalance(text) {
  const id = 'row-demo-balance';
  const old = document.getElementById(id);

  if (text === null) {
    old?.remove();
    return false;
  }

  const logout = [...document.querySelectorAll('button')]
    .find(b => b.textContent.trim() === 'Đăng xuất');

  if (!logout || document.querySelector('input[type=password]')) {
    old?.remove();
    return false;
  }

  const panel = old ?? document.createElement('span');

  panel.id = id;
  panel.setAttribute('role', 'status');
  panel.setAttribute('aria-live', 'polite');

  Object.assign(panel.style, {
    display: 'inline-flex',
    alignItems: 'center',
    gap: '8px',
    padding: '8px 14px',
    borderRadius: '12px',
    background: '#ecfdf5',
    color: '#065f46',
    border: '1px solid #a7f3d0',
    fontSize: '14px',
    fontWeight: '600',
    whiteSpace: 'nowrap'
  });

  panel.textContent = `Số dư ví · ${text} · Dữ liệu demo`;

  if (!old) logout.before(panel);

  return true;
}

export function balanceController({
  enabled = false, read, render
}) {
  let authenticated = false;
  let generation = 0;

  async function clear() {
    generation++;
    authenticated = false;
    if (enabled) await render(null);
  }

  async function refresh() {
    if (!enabled || !authenticated) return;

    const version = ++generation;

    await render('Đang cập nhật…');

    if (!authenticated || version !== generation) return;

    let text;

    try {
      text = formatBalance(await read());
    } catch {
      text = 'Chưa cập nhật';
    }

    if (authenticated && version === generation) {
      await render(text);
    }
  }

  async function activate() {
    if (!enabled) return;
    authenticated = true;
    await refresh();
  }

  return { activate, refresh, clear };
}
