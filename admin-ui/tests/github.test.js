import test from 'node:test';
import assert from 'node:assert/strict';
import {
  connectErrorModal,
  connectNoticeKind,
  filterPlatformRepos,
  initialWebhookNotification,
  isTimeoutError,
  mergeRepos,
  validateConnectInput,
} from '../src/github.js';

test('合并后续页时更新已有白名单条目并保留其他仓库', () => {
  const first = [{ canonical: 'a/app', enabled: true }, { canonical: 'b/api', enabled: false }];
  const next = [{ canonical: 'a/app', enabled: true, fullName: 'A/App' }, { canonical: 'c/app', enabled: false }];
  assert.deepEqual(mergeRepos(first, next), [next[0], first[1], next[1]]);
});

test('筛选平台仓库列表不区分大小写', () => {
  const items = [
    { fullName: 'Acme/Api', canonical: 'acme/api' },
    { fullName: 'Team/Sub/Order', canonical: 'gitlab:team/sub/order' },
  ];
  assert.equal(filterPlatformRepos(items, '').length, 2);
  assert.deepEqual(
    filterPlatformRepos(items, 'SUB/ord').map((i) => i.canonical),
    ['gitlab:team/sub/order'],
  );
});

test('根据 Webhook 结果映射提示级别', () => {
  assert.equal(connectNoticeKind('CREATED'), 'success');
  assert.equal(connectNoticeKind('UPDATED'), 'success');
  assert.equal(connectNoticeKind('REMOVED'), 'success');
  assert.equal(connectNoticeKind('PERMISSION_DENIED'), 'warning');
  assert.equal(connectNoticeKind('MANUAL_REQUIRED'), 'warning');
  assert.equal(connectNoticeKind('FAILED'), 'error');
});

test('未存入令牌且未输入令牌时提示请填入令牌，已存入时允许直接连接', () => {
  const missingGh = validateConnectInput({
    gitlab: false,
    token: '   ',
    url: '',
    config: { tokenConfigured: false },
  });
  assert.equal(missingGh.ok, false);
  assert.equal(missingGh.title, '请填入令牌');
  assert.equal(missingGh.field, 'token');

  const storedGh = validateConnectInput({
    gitlab: false,
    token: '',
    url: '',
    config: { tokenConfigured: true },
  });
  assert.deepEqual(storedGh, { ok: true, switched: false });

  const switchedGl = validateConnectInput({
    gitlab: true,
    token: '',
    url: 'https://git.internal.example',
    config: { url: 'https://gitlab.com', tokenConfigured: true },
  });
  assert.equal(switchedGl.ok, false);
  assert.equal(switchedGl.title, '请填入令牌');
  assert.equal(switchedGl.field, 'token');

  const invalidGlUrl = validateConnectInput({
    gitlab: true,
    token: 'glpat-1234',
    url: 'not-a-url',
    config: { url: 'https://gitlab.com', tokenConfigured: false },
  });
  assert.equal(invalidGlUrl.ok, false);
  assert.equal(invalidGlUrl.field, 'url');
});

test('连接错误按超时、缺令牌与普通失败分类映射弹窗文案', () => {
  assert.equal(isTimeoutError({ code: 'TIMEOUT', message: '连接 GitHub 超时' }), true);
  assert.equal(isTimeoutError({ status: 504, message: 'Gateway Timeout' }), true);
  assert.equal(isTimeoutError({ name: 'AbortError', message: 'aborted' }), true);
  assert.equal(isTimeoutError({ code: 'AUTHENTICATION_FAILED', message: '令牌无效' }), false);

  const timeoutModal = connectErrorModal({ code: 'TIMEOUT', message: '连接 GitHub 超时' }, 'GitHub');
  assert.equal(timeoutModal.kind, 'error');
  assert.equal(timeoutModal.title, '连接超时');

  const tokenModal = connectErrorModal(
    { code: 'INVALID_CONFIGURATION', message: '请先填写 GitHub 令牌' },
    'GitHub',
  );
  assert.equal(tokenModal.kind, 'warning');
  assert.equal(tokenModal.title, '请填入令牌');

  const authModal = connectErrorModal(
    { code: 'AUTHENTICATION_FAILED', message: 'GitHub 令牌无效或已过期' },
    'GitHub',
  );
  assert.equal(authModal.kind, 'error');
  assert.equal(authModal.title, '连接失败');
});

test('Webhook 通知未配置时开关默认打开，已保存配置时保留已保存开关状态', () => {
  const unconfigured = initialWebhookNotification({
    enabled: false,
    url: '',
    authType: 'STANDARD_WEBHOOKS',
    secretConfigured: false,
    configured: false,
  });
  assert.equal(unconfigured.enabled, true);

  const disabledSaved = initialWebhookNotification({
    enabled: false,
    url: 'https://api.grok.com/v1/automations/webhook/ep',
    authType: 'STANDARD_WEBHOOKS',
    secretConfigured: true,
    configured: false,
  });
  assert.equal(disabledSaved.enabled, false);

  const enabledSaved = initialWebhookNotification({
    enabled: true,
    url: 'https://api.grok.com/v1/automations/webhook/ep',
    authType: 'STANDARD_WEBHOOKS',
    secretConfigured: true,
    configured: true,
  });
  assert.equal(enabledSaved.enabled, true);
});
