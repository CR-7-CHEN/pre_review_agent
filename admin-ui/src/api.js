export function createApi(
  fetcher = fetch,
  onExpired = () => {},
  base = import.meta.env?.BASE_URL || '/',
  onForbidden = () => {},
) {
  const prefix = base.replace(/\/+$/, '');
  async function send(url, options = {}) {
    const { timeoutMs, ...fetchOptions } = options;
    let controller;
    let timer;
    if (timeoutMs > 0) {
      controller = new AbortController();
      timer = setTimeout(() => controller.abort(), timeoutMs);
      fetchOptions.signal = controller.signal;
    }
    let response;
    try {
      response = await fetcher(prefix + '/' + url.replace(/^\/+/, ''), {
        credentials: 'same-origin',
        cache: 'no-store',
        ...fetchOptions,
      });
    } catch (error) {
      if (
        controller?.signal.aborted ||
        error?.name === 'AbortError' ||
        error?.name === 'TimeoutError'
      ) {
        throw Object.assign(new Error('连接超时，请检查网络后重试。'), {
          code: 'TIMEOUT',
        });
      }
      throw new Error('无法连接管理服务，请检查网络。');
    } finally {
      if (timer) clearTimeout(timer);
    }
    const result = await response.json().catch(() => ({}));
    if (!response.ok) {
      if (response.status === 401 && !url.startsWith('/api/auth/')) onExpired();
      if (response.status === 403 && !url.startsWith('/api/auth/')) onForbidden();
      const timedOut = response.status === 408 || response.status === 504;
      const fallback =
        response.status === 403
          ? '请求被拒绝，请重新登录后再试。'
          : timedOut
            ? '连接超时，请稍后重试。'
            : '请求未完成，请重试。';
      throw Object.assign(new Error(result.message || fallback), {
        status: response.status,
        code: result.code || (timedOut ? 'TIMEOUT' : undefined),
      });
    }
    return result;
  }
  async function write(url, method, body, form = false, options = {}) {
    const { timeoutMs, ...rest } = options;
    const deadline = timeoutMs > 0 ? Date.now() + timeoutMs : 0;
    const remaining = () => {
      if (!deadline) return undefined;
      const left = deadline - Date.now();
      if (left <= 0) {
        throw Object.assign(new Error('连接超时，请检查网络后重试。'), {
          code: 'TIMEOUT',
        });
      }
      return left;
    };
    const { token, headerName } = await send('/api/auth/csrf', {
      timeoutMs: remaining(),
    });
    return send(url, {
      ...rest,
      timeoutMs: remaining(),
      method,
      headers: {
        ...rest.headers,
        [headerName]: token,
        ...(form ? {} : { 'Content-Type': 'application/json' }),
      },
      body: form ? new URLSearchParams(body) : JSON.stringify(body),
    });
  }
  return {
    get: send,
    put: (url, body, options) => write(url, 'PUT', body, false, options),
    post: (url, body, options) => write(url, 'POST', body, false, options),
    delete: (url, body, options) => write(url, 'DELETE', body, false, options),
    login: (username, password) =>
      write('/api/auth/login', 'POST', { username, password }, true),
    logout: () => write('/api/auth/logout', 'POST', {}),
  };
}
