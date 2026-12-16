import test from 'node:test';
import assert from 'node:assert/strict';
import { createApi } from '../src/api.js';
const reply = (body, status = 200) => Response.json(body, { status });
test('删除指标带 CSRF、部署前缀和原内容，冲突状态交给编辑器处理', async () => {
  const calls = [];
  const api = createApi(async (url, options) => {
    calls.push([url, options]);
    return url.endsWith('/csrf')
      ? reply({ token: 'token', headerName: 'X-CSRF-TOKEN' })
      : reply({ message: '内容已变化' }, 409);
  }, () => {}, '/pr/');
  await assert.rejects(api.delete('/api/admin/rules/R1', { previousContent: '# 原内容' }), { status: 409 });
  assert.deepEqual(calls.map(([url]) => url), ['/pr/api/auth/csrf', '/pr/api/admin/rules/R1']);
  assert.equal(calls[1][1].method, 'DELETE');
  assert.equal(calls[1][1].headers['X-CSRF-TOKEN'], 'token');
  assert.deepEqual(JSON.parse(calls[1][1].body), { previousContent: '# 原内容' });
});
test('登录采用表单与当前 CSRF，登录后写请求重新获取令牌', async () => {
  const calls = [];
  let csrf = 0;
  const api = createApi(async (url, config) => {
    calls.push([url, config]);
    return url.endsWith('/csrf')
      ? reply({ token: 't' + ++csrf, headerName: 'X-CSRF-TOKEN' })
      : reply({ ok: true });
  });
  await api.login('测试员', 'placeholder');
  await api.put('/api/admin/model', { apiKey: '' });
  assert.deepEqual(
    calls.map((c) => c[0]),
    ['/api/auth/csrf', '/api/auth/login', '/api/auth/csrf', '/api/admin/model'],
  );
  assert.equal(calls[1][1].body.get('username'), '测试员');
  assert.equal(calls[1][1].headers['X-CSRF-TOKEN'], 't1');
  assert.equal(calls[3][1].headers['X-CSRF-TOKEN'], 't2');
  assert.deepEqual(JSON.parse(calls[3][1].body), { apiKey: '' });
});
test('401 清除已登录界面；失败探测结果可由表单展示', async () => {
  let expired = 0;
  const api = createApi(
    async (url) =>
      url.endsWith('/csrf')
        ? reply({ token: 't', headerName: 'x-csrf' })
        : url.endsWith('/test')
          ? reply({ ok: false, code: 'INVALID_KEY', message: '密钥无效' })
          : reply({ message: '会话已过期' }, 401),
    () => expired++,
  );
  await assert.rejects(api.get('/api/admin/model'), { status: 401 });
  assert.equal(expired, 1);
  assert.equal((await api.post('/api/admin/model/test', {})).ok, false);
});
test('/pr/ 部署前缀覆盖读取、登录、CSRF、保存、测试和退出', async () => {
  const calls = [];
  let csrf = 0;
  const api = createApi(
    async (url, config) => {
      calls.push([url, config]);
      return url.endsWith('/csrf')
        ? reply({ token: 't' + ++csrf, headerName: 'X-CSRF-TOKEN' })
        : reply({ ok: true });
    },
    () => {},
    '/pr/',
  );
  await api.get('/api/auth/session');
  await api.login('测试员', 'placeholder');
  await api.put('/api/admin/model', { apiKey: '' });
  await api.post('/api/admin/notification/test', { method: 'EMAIL' });
  await api.get('/api/admin/reviews/example');
  await api.logout();
  assert.deepEqual(calls.map(([url]) => url), [
    '/pr/api/auth/session',
    '/pr/api/auth/csrf',
    '/pr/api/auth/login',
    '/pr/api/auth/csrf',
    '/pr/api/admin/model',
    '/pr/api/auth/csrf',
    '/pr/api/admin/notification/test',
    '/pr/api/admin/reviews/example',
    '/pr/api/auth/csrf',
    '/pr/api/auth/logout',
  ]);
  assert.equal(calls[2][1].body.get('username'), '测试员');
  assert.equal(calls[2][1].body.get('password'), 'placeholder');
  assert.deepEqual(JSON.parse(calls[4][1].body), { apiKey: '' });
  assert.deepEqual(JSON.parse(calls[6][1].body), { method: 'EMAIL' });
  for (const [i, index] of [2, 4, 6, 9].entries()) {
    assert.equal(calls[index][1].headers['X-CSRF-TOKEN'], 't' + (i + 1));
  }
  for (const [, config] of calls) {
    assert.equal(config.credentials, 'same-origin');
    assert.equal(config.cache, 'no-store');
  }
});
test('/pr/ 下仅管理请求的 401 触发过期处理，认证请求不触发', async () => {
  const calls = [];
  let expired = 0;
  const api = createApi(
    async (url) => {
      calls.push(url);
      return url.endsWith('/csrf')
        ? reply({ token: 't', headerName: 'X-CSRF-TOKEN' })
        : reply({ message: '未登录' }, 401);
    },
    () => expired++,
    '/pr/',
  );
  await assert.rejects(api.get('/api/auth/session'), { status: 401 });
  await assert.rejects(api.login('测试员', 'placeholder'), { status: 401 });
  await assert.rejects(api.logout(), { status: 401 });
  assert.equal(expired, 0);
  await assert.rejects(api.get('/api/admin/reviews'), { status: 401 });
  assert.equal(expired, 1);
  assert.ok(calls.every((url) => url.startsWith('/pr/api/')));
});
test('支持请求超时中止并将 504 识别为 TIMEOUT', async () => {
  const api = createApi(async (url, config) => {
    if (url.endsWith('/csrf')) {
      return reply({ token: 't', headerName: 'X-CSRF-TOKEN' });
    }
    if (url.endsWith('/slow')) {
      return new Promise((_, reject) => {
        config.signal?.addEventListener('abort', () => {
          const err = new Error('aborted');
          err.name = 'AbortError';
          reject(err);
        });
      });
    }
    return reply({}, 504);
  });
  await assert.rejects(
    api.post('/api/admin/github/slow', {}, { timeoutMs: 25 }),
    (err) => err.code === 'TIMEOUT' && err.message.includes('超时'),
  );
  await assert.rejects(
    api.post('/api/admin/github/gateway-timeout', {}),
    (err) => err.status === 504 && err.code === 'TIMEOUT' && err.message.includes('超时'),
  );
});
