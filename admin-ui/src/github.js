export function filterPlatformRepos(items, query) {
  const q = (query || '').trim().toLowerCase();
  if (!q) return items || [];
  return (items || []).filter(
    (item) =>
      (item.fullName || '').toLowerCase().includes(q) ||
      (item.canonical || '').toLowerCase().includes(q),
  );
}

export function connectNoticeKind(webhookStatus) {
  if (webhookStatus === 'FAILED') return 'error';
  if (webhookStatus === 'PERMISSION_DENIED' || webhookStatus === 'MANUAL_REQUIRED')
    return 'warning';
  return 'success';
}

export function mergeRepos(current, next) {
  const items = new Map(current.map((item) => [item.canonical, item]));
  for (const item of next) items.set(item.canonical, item);
  return [...items.values()];
}

export function validateConnectInput({ gitlab, token, url, config }) {
  const trimmedToken = (token || '').trim();
  const trimmedUrl = (url || '').trim();
  let switched = false;
  if (gitlab && trimmedUrl) {
    let parsed;
    try {
      parsed = new URL(trimmedUrl);
    } catch {
      return {
        ok: false,
        kind: 'warning',
        title: 'GitLab 地址无效',
        content: '请输入有效的 HTTPS GitLab 根地址（例如 https://gitlab.com）。',
        field: 'url',
      };
    }
    if (parsed.protocol !== 'https:') {
      return {
        ok: false,
        kind: 'warning',
        title: 'GitLab 地址无效',
        content: 'GitLab 地址必须使用 HTTPS 协议（例如 https://gitlab.com）。',
        field: 'url',
      };
    }
    switched = parsed.origin !== config?.url;
    if (switched && !trimmedToken) {
      return {
        ok: false,
        kind: 'warning',
        title: '请填入令牌',
        content: '更换 GitLab 实例时，请先填入新实例的令牌。',
        field: 'token',
      };
    }
  }
  if (!trimmedToken && !config?.tokenConfigured) {
    return {
      ok: false,
      kind: 'warning',
      title: '请填入令牌',
      content: `请先填入 ${gitlab ? 'GitLab' : 'GitHub'} 令牌后再点击连接。`,
      field: 'token',
    };
  }
  return { ok: true, switched };
}

export function isTimeoutError(error) {
  return Boolean(
    error &&
      (error.code === 'TIMEOUT' ||
        error.status === 408 ||
        error.status === 504 ||
        error.name === 'AbortError' ||
        error.name === 'TimeoutError' ||
        (typeof error.message === 'string' && error.message.includes('超时'))),
  );
}

export function connectErrorModal(error, label) {
  if (isTimeoutError(error)) {
    return {
      kind: 'error',
      title: '连接超时',
      content: error?.message || `连接 ${label} 超时，请检查网络或稍后重试。`,
    };
  }
  if (
    error?.code === 'INVALID_CONFIGURATION' &&
    typeof error.message === 'string' &&
    error.message.includes('令牌') &&
    (error.message.includes('填写') || error.message.includes('填入'))
  ) {
    return {
      kind: 'warning',
      title: '请填入令牌',
      content: error.message,
    };
  }
  return {
    kind: 'error',
    title: '连接失败',
    content: error?.message || `连接 ${label} 失败，请稍后重试。`,
  };
}

export function initialWebhookNotification(initial) {
  const hasSavedConfig = Boolean(initial?.url || initial?.secretConfigured);
  return {
    ...initial,
    enabled: hasSavedConfig ? Boolean(initial?.enabled) : true,
  };
}
