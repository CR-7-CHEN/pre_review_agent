import test from 'node:test';
import assert from 'node:assert/strict';
import { createApi } from '../src/api.js';
const reply = (body, status = 200) => Response.json(body, { status });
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
