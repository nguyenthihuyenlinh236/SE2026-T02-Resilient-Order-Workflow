// Opt-in Playwright regression for a disposable HTTPS fixture. No response fixtures.
import assert from 'node:assert/strict';

export async function login(page, origin, username, password) {
  await page.goto(origin);
  await page.locator('#username').fill(username);
  await page.locator('#password').fill(password);
  await page.getByRole('button', { name: 'Đăng nhập' }).click();
  await page.locator('#store').waitFor();
}

export async function checkout(page, capture) {
  const byName = name => page.getByRole('button', { name, exact: true });
  await page.locator('#store').fill('STORE-001');
  await byName('Xem cửa hàng').click();
  await page.getByLabel('Số lượng Fixture').fill('2');
  await capture('catalog');
  await byName('Thêm vào giỏ').click();
  await byName('Giỏ hàng (1)').click();
  const send = byName('Đặt hàng');
  assert.ok(await send.isDisabled());
  await page.locator('#consent').check();
  assert.ok(await send.isEnabled());
  const quantity = page.getByLabel('Số lượng Fixture');
  await quantity.fill('3');
  assert.ok(await send.isDisabled());
  await quantity.fill('2');
  await byName('Cập nhật').click();
  await page.locator('#consent').check();
  await capture('consent');

  const posts = [];
  let first;
  const path = '/api/v1/orders';
  const intercept = async route => {
    const req = route.request();
    const headers = req.headers();
    posts.push({ key: headers['idempotency-key'], trace: headers['x-correlation-id'], payload: req.postData() });
    if (posts.length !== 1) return route.continue();
    // Drop the response only after Order has accepted the real POST.
    try {
      const response = await route.fetch({ maxRedirects: 0, maxRetries: 0 });
      first = { status: response.status(), body: await response.json() };
    } catch {
      // Playwright transport errors may include raw cookie and CSRF headers.
      first = undefined;
    } finally {
      await route.abort('failed');
    }
  };
  await page.route('**' + path, intercept);
  await send.evaluate(node => { node.click(); node.click(); });
  const retry = byName('Gửi lại cùng yêu cầu');
  await retry.waitFor();
  assert.equal(posts.length, 1);
  assert.equal(first?.status, 202, 'Expected a real Create response before dropping it');
  assert.equal(first.body.status, 'PENDING');
  await capture('lost-response');
  const reply = page.waitForResponse(r => r.url().endsWith(path) && r.status() === 202);
  await retry.click();
  const admission = await (await reply).json();
  await page.getByText(/^PENDING/).first().waitFor();
  await page.unroute('**' + path, intercept);
  assert.equal(posts.length, 2);
  assert.deepEqual(posts[1], posts[0]);
  assert.ok(posts[0].key && posts[0].trace === admission.correlationId);
  assert.deepEqual(admission, first.body);
  assert.deepEqual(JSON.parse(posts[0].payload), {
    storeId: 'STORE-001', items: [{ sku: 'SKU-001', quantity: 2 }],
    paymentMethod: 'MOCK_BALANCE', paymentConsent: true,
  });
  await capture('pending');
  return { ...posts[0], admission };
}

export async function confirmed(page, orderId, capture) {
  await page.getByRole('heading', { name: 'Đơn hàng đã được xác nhận' }).waitFor({ timeout: 180000 });
  assert.ok((await page.locator('#screen').innerText()).includes(orderId));
  await capture('confirmed');
}

export async function expire(page, capture) {
  // The disposable Order profile must have reached its absolute session timeout.
  assert.ok((await page.context().cookies()).some(cookie => cookie.name === 'ROWSESSION'));
  const denied = page.waitForResponse(r => r.url().endsWith('/api/v1/auth/me') && r.status() === 401);
  await page.getByRole('button', { name: 'Về giỏ hàng' }).click();
  await page.getByRole('button', { name: 'Đơn vừa đặt' }).click();
  await denied;
  await page.locator('#username').waitFor();
  assert.equal(await page.locator('#screen').getByText(/ORD-/).count(), 0);
  await capture('expired');
}
