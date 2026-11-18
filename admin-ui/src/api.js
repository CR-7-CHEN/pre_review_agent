export function createApi(
  fetcher = fetch,
  onExpired = () => {},
  base = import.meta.env?.BASE_URL || '/',
) {
  const prefix = base.replace(/\/+$/, '');
  async function send(url, options = {}) {
    let response;
    try {
      response = await fetcher(prefix + '/' + url.replace(/^\/+/, ''), {
        credentials: 'same-origin',
        cache: 'no-store',
        ...options,
      });
    } catch {
      throw new Error('无法连接管理服务，请检查网络。');
    }
    const result = await response.json().catch(() => ({}));
    if (!response.ok) {
      if (response.status === 401 && !url.startsWith('/api/auth/')) onExpired();
      const fallback =
        response.status === 403
          ? '请求被拒绝，请重新登录后再试。'
          : '请求未完成，请重试。';
      throw Object.assign(new Error(result.message || fallback), {
        status: response.status,
        code: result.code,
      });
    }
    return result;
  }
  async function write(url, method, body, form = false) {
    const { token, headerName } = await send('/api/auth/csrf');
    return send(url, {
      method,
      headers: {
        [headerName]: token,
        ...(form ? {} : { 'Content-Type': 'application/json' }),
      },
      body: form ? new URLSearchParams(body) : JSON.stringify(body),
    });
  }
  return {
    get: send,
    put: (url, body) => write(url, 'PUT', body),
    post: (url, body) => write(url, 'POST', body),
    delete: (url, body) => write(url, 'DELETE', body),
    login: (username, password) =>
      write('/api/auth/login', 'POST', { username, password }, true),
    logout: () => write('/api/auth/logout', 'POST', {}),
  };
}
