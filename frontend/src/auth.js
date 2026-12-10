export class ApiError extends Error {
  constructor(status, code) {
    super('Yêu cầu không thành công.');
    this.status = status;
    this.code = code;
  }
}

export function createSession(fetcher = fetch) {
  let csrf;
  let context = new AbortController();

  function clear() {
    context.abort();
    context = new AbortController();
    csrf = undefined;
  }

  async function request(path, options = {}) {
    const active = context.signal;
    const signal = options.signal ? AbortSignal.any([active, options.signal]) : active;
    const response = await fetcher(path, { ...options, credentials: 'same-origin', cache: 'no-store',
      redirect: 'error', signal });
    signal.throwIfAborted();
    if (!response.ok && response.status !== 304) {
      const error = await response.json().catch(() => null);
      signal.throwIfAborted();
      throw new ApiError(response.status, error?.error?.code);
    }
    return response;
  }

  async function bootstrap() {
    const active = context.signal;
    const response = await request('/api/v1/auth/csrf');
    const body = await response.json();
    active.throwIfAborted();
    if (body?.headerName !== 'X-CSRF-TOKEN' || typeof body.token !== 'string' || !body.token) {
      throw new TypeError('CSRF bootstrap không hợp lệ.');
    }
    csrf = body.token;
  }

  async function me() {
    const active = context.signal;
    const response = await request('/api/v1/auth/me');
    const principal = await response.json();
    active.throwIfAborted();
    if (typeof principal?.principalId !== 'string' || !principal.principalId.trim()
        || typeof principal.displayName !== 'string' || !Array.isArray(principal.roles)) {
      throw new TypeError('Dữ liệu phiên không hợp lệ.');
    }
    return principal;
  }

  async function mutate(route, body) {
    if (!csrf) throw new ApiError(403, 'CSRF_REQUIRED');
    const headers = { 'X-CSRF-TOKEN': csrf };
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const response = await request('/api/v1/auth/' + route, { method: 'POST', headers, body });
    if (response.status !== 204) throw new TypeError('Kết quả phiên không hợp lệ.');
  }

  return {
    clear, request, bootstrap, me,
    async login(username, password) {
      await mutate('login', JSON.stringify({ username, password }));
      clear();
      await bootstrap();
      return me();
    },
    async logout() {
      try {
        await mutate('logout');
      } finally {
        clear();
      }
    },
  };
}
