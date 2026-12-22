import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Button, Checkbox, Input, Modal, Radio, Switch } from 'antd';
import { Field, Note } from './common.jsx';
import {
  connectErrorModal,
  connectNoticeKind,
  filterPlatformRepos,
  initialWebhookNotification,
  mergeRepos,
  validateConnectInput,
} from './github.js';
import { repositoryChangeText } from './account.js';

const CONNECT_TIMEOUT_MS = 35000;

function useSettings(api, path, saved) {
  const [busy, setBusy] = useState(''),
    [note, setNote] = useState(null);
  const run = async (mode, body) => {
    setBusy(mode);
    setNote(null);
    try {
      if (mode === 'test') {
        const r = await api.post(path + '/test', body);
        setNote({
          kind: r.ok ? 'success' : 'warning',
          text: r.ok ? r.message : r.message + ' 仍可保存当前配置。',
        });
      } else {
        const r = await api.put(path, body);
        saved(r);
        setNote({ kind: 'success', text: '设置已保存，下次评审生效。' });
      }
    } catch (e) {
      setNote({ kind: 'error', text: e.message });
    } finally {
      setBusy('');
    }
  };
  return { busy, note, run, clear: () => setNote(null) };
}
function actions(event) {
  event.preventDefault();
  return event.nativeEvent.submitter?.value === 'test' ? 'test' : 'save';
}
function Buttons({ busy, testText, disabled = false }) {
  return (
    <div className="actions">
      <Button
        type="primary"
        htmlType="submit"
        value="save"
        loading={busy === 'save'}
        disabled={!!busy || disabled}
      >
        保存设置
      </Button>
      {testText && (
        <Button
          htmlType="submit"
          value="test"
          loading={busy === 'test'}
          disabled={!!busy}
        >
          {testText}
        </Button>
      )}
    </div>
  );
}
function ManualWebhook({ api, platform, item, connectionId, url, disabled }) {
  const [copying, setCopying] = useState(false);
  const [feedback, setFeedback] = useState(null);
  async function copy(secret) {
    setCopying(true);
    setFeedback(null);
    try {
      const value = secret
        ? (await api.post(`/api/admin/${platform}/webhook-secret`, {
            repository: item.fullName,
            connectionId,
          })).secret
        : url;
      if (!value) throw new Error('未获取到可复制的内容');
      await navigator.clipboard.writeText(value);
      setFeedback({ kind: 'success', text: secret ? 'Secret 已复制' : '地址已复制' });
    } catch (error) {
      setFeedback({
        kind: 'error',
        text: error.status ? error.message : '复制失败，请允许管理台访问剪贴板后重试。',
      });
    } finally {
      setCopying(false);
    }
  }
  return (
    <div className="webhook-box">
      <div className="webhook-box-head">
        <span>
          {platform === 'github'
            ? 'GitHub · 选择 application/json 和 Pull requests'
            : 'GitLab · 选择 Merge request events 并启用 SSL 验证'}
        </span>
        <div className="webhook-actions">
          <Button size="small" disabled={disabled || copying || !url} onClick={() => copy(false)}>
            复制地址
          </Button>
          <Button size="small" disabled={disabled || copying} onClick={() => copy(true)}>
            复制 Secret
          </Button>
        </div>
      </div>
      {url ? (
        <code className="mono webhook-url">{url}</code>
      ) : (
        <small>请从公网 HTTPS 地址打开管理台以获取 Webhook 地址。</small>
      )}
      <Note value={feedback} />
    </div>
  );
}

export function PlatformForm({ api, platform, initial, readOnly = false, team = false, onConfigChange, onRepositoriesChange }) {
  const gitlab = platform === 'gitlab';
  const label = gitlab ? 'GitLab' : 'GitHub';
  const path = '/api/admin/' + platform;
  const [config, setConfig] = useState(initial);
  const [url, setUrl] = useState('');
  const [token, setToken] = useState('');
  const [repos, setRepos] = useState(null);
  const [query, setQuery] = useState('');
  const [busy, setBusy] = useState('load');
  const [connection, setConnection] = useState('');
  const [note, setNote] = useState(null);
  const [expanded, setExpanded] = useState('');
  const [changes, setChanges] = useState({});
  const [modal, modalContext] = Modal.useModal();
  const tokenInputRef = useRef(null);
  const urlInputRef = useRef(null);
  const editing = Boolean(token || url);
  const isBusy = Boolean(busy);
  const locked = isBusy || editing;

  useEffect(() => {
    let current = true;
    async function load() {
      try {
        const data = await api.get(path + '/repositories' + (initial.tokenConfigured ? '' : '?local=true'));
        if (current) setRepos({ ...data, page: 1 });
      } catch (error) {
        if (!current) return;
        setNote({ kind: 'error', text: error.message });
        if (initial.tokenConfigured && error.status !== 401) {
          try {
            const local = await api.get(path + '/repositories?local=true');
            if (current) setRepos({ ...local, page: 1 });
          } catch (fallbackError) {
            if (current) setNote({ kind: 'error', text: fallbackError.message });
          }
        }
      } finally {
        if (current) setBusy('');
      }
    }
    void load();
    return () => { current = false; };
  }, [api, initial.tokenConfigured, path]);

  const reloadChanges = useCallback(
    // 只是旁注，读不到时不影响开关仓库
    () => api.get('/api/admin/repositories/changes').then(setChanges).catch(() => {}),
    [api],
  );
  useEffect(() => {
    void reloadChanges();
  }, [reloadChanges]);

  async function connect(event) {
    event.preventDefault();
    if (isBusy) return;
    const check = validateConnectInput({ gitlab, token, url, config });
    if (!check.ok) {
      modal.warning({
        title: check.title,
        content: check.content,
        okText: '知道了',
        afterClose: () => {
          if (check.field === 'url') urlInputRef.current?.focus();
          else if (check.field === 'token') tokenInputRef.current?.focus();
        },
      });
      return;
    }
    if (
      gitlab &&
      check.switched &&
      repos?.items.some((item) => item.enabled) &&
      !window.confirm(
        '切换 GitLab 实例后需要重新勾选项目，旧实例的 Webhook 需在原项目中清理。确认切换？',
      )
    )
      return;
    setBusy('connect');
    setNote(null);
    setExpanded('');
    try {
      const body = { token: token.trim() };
      if (gitlab) body.url = url.trim();
      const version = gitlab && repos?.connectionId ? '?connectionId=' + repos.connectionId : '';
      const result = await api.post(path + '/connect' + version, body, {
        timeoutMs: CONNECT_TIMEOUT_MS,
      });
      setConfig(result.config);
      setConnection(result.message);
      setRepos({ ...result.repositories, page: 1 });
      setQuery('');
      setToken('');
      setUrl('');
      onConfigChange?.(result.config);
      onRepositoriesChange?.();
      void reloadChanges();
      modal.success({
        title: '连接成功',
        content: result.message || `已成功连接 ${label}。`,
        okText: '知道了',
      });
    } catch (error) {
      if (error.status === 401) return;
      const dialog = connectErrorModal(error, label);
      setNote({
        kind: dialog.kind === 'warning' ? 'warning' : 'error',
        text: dialog.content,
      });
      modal[dialog.kind]({
        title: dialog.title,
        content: dialog.content,
        okText: '知道了',
      });
    } finally {
      setBusy('');
    }
  }

  async function more() {
    setBusy('more');
    setNote(null);
    try {
      const page = repos.page + 1;
      const data = await api.get(`${path}/repositories?page=${page}&connectionId=${repos.connectionId}`);
      setRepos({ ...data, page, items: mergeRepos(repos.items, data.items) });
    } catch (error) {
      setNote({ kind: 'error', text: error.message });
    } finally {
      setBusy('');
    }
  }

  async function toggle(item, enabled) {
    if (locked) return;
    setBusy(item.canonical);
    setNote(null);
    try {
      const result = await api.post(path + '/repositories/connect', {
        repository: item.fullName,
        enabled,
        connectionId: repos.connectionId,
      });
      setRepos({
        ...repos,
        items: repos.items.map((repo) => ({
          ...repo,
          enabled: result.repositories.includes(repo.canonical),
        })),
      });
      const kind = connectNoticeKind(result.webhookStatus);
      setExpanded(!readOnly && result.enabled && kind !== 'success' ? item.canonical : '');
      setNote({ kind, text: item.fullName + '：' + result.message });
      onRepositoriesChange?.(result.repositories);
      void reloadChanges();
    } catch (error) {
      setNote({ kind: 'error', text: item.fullName + '：' + error.message });
    } finally {
      setBusy('');
    }
  }

  const visible = filterPlatformRepos(repos?.items, query);
  return (
    <>
      {modalContext}
      {readOnly ? (
        !config.tokenConfigured && <p className="sub">尚未连接 {label}，请联系团队管理员配置。</p>
      ) : (
        <form onSubmit={connect} onChange={() => setNote(null)} noValidate>
          {gitlab && (
            <Field
              id="gitlab-url"
              label="GitLab 地址"
              hint={`当前实例为 ${config.url}。切换实例需用新令牌，并重新勾选 GitLab 项目。`}
            >
              <Input
                ref={urlInputRef}
                id="gitlab-url"
                aria-describedby="gitlab-url-hint"
                type="url"
                value={url}
                disabled={isBusy}
                onChange={(event) => setUrl(event.target.value)}
                placeholder="https://gitlab.com"
              />
            </Field>
          )}
          <Field
            id={platform + '-token'}
            label={label + ' 令牌'}
            hint={gitlab
              ? '需要 api 和 read_repository 权限。自动配置 Webhook 需要项目管理权限。'
              : '需要 Contents 只读和 Pull requests 读写权限。可选 Webhooks 读写权限用于自动配置。'}
          >
            <Input
              ref={tokenInputRef}
              id={platform + '-token'}
              aria-describedby={platform + '-token-hint'}
              type="password"
              autoComplete="new-password"
              disabled={isBusy}
              value={token}
              onChange={(event) => setToken(event.target.value)}
              placeholder={config.tokenConfigured ? '留空使用已保存的令牌' : '输入 ' + label + ' 令牌'}
            />
          </Field>
          <div className="actions">
            <Button type="primary" htmlType="submit" disabled={isBusy} loading={busy === 'connect'}>
              连接
            </Button>
            {!editing && connection && <span role="status">{connection}</span>}
          </div>
          {team && (
            <p className="sub platform-tip">团队成员能看到该令牌可以访问的全部仓库名，建议使用只包含团队仓库的令牌。</p>
          )}
        </form>
      )}
      <Note value={note} />
      {busy === 'load' && <p className="sub">正在读取仓库…</p>}
      {repos && (config.tokenConfigured || repos.items.length > 0) && (
        <div className="repo-picker">
          <div className="repo-picker-head">
            <b>评审仓库</b>
            <small>
              {editing
                ? '请先连接新令牌或清空输入。'
                : readOnly
                  ? '打开后自动评审新的 PR / MR。最多启用 100 个仓库。'
                  : '最多启用 100 个仓库，权限不足时可手动配置 Webhook。'}
            </small>
          </div>
          <Input
            allowClear
            placeholder={repos.truncated ? `搜索已加载的 ${label} 仓库` : `搜索 ${label} 仓库`}
            value={query}
            onChange={(event) => setQuery(event.target.value)}
          />
          {visible.length === 0 ? (
            <p className="sub repo-picker-empty">没有匹配的仓库。</p>
          ) : (
            <ul className="repo-picker-list">
              {visible.map((item) => (
                <li key={item.canonical} className="repo-picker-row">
                  <div className="repo-picker-meta">
                    <span className="mono">{item.fullName}</span>
                    {item.privateRepo != null && (
                      <span className="repo-badge">{item.privateRepo ? '私有' : '公开'}</span>
                    )}
                    {changes[item.canonical] && (
                      <small className="repo-change">{repositoryChangeText(changes[item.canonical])}</small>
                    )}
                  </div>
                  <div className="webhook-actions">
                    {item.enabled && !readOnly && (
                      <Button
                        type="link"
                        size="small"
                        disabled={locked}
                        aria-expanded={expanded === item.canonical}
                        onClick={() => setExpanded(expanded === item.canonical ? '' : item.canonical)}
                      >
                        手动配置
                      </Button>
                    )}
                    <Switch
                      checked={item.enabled}
                      loading={busy === item.canonical}
                      disabled={locked || (!config.tokenConfigured && !item.enabled)}
                      aria-label={`启用 ${item.fullName}`}
                      onChange={(checked) => toggle(item, checked)}
                    />
                  </div>
                  {item.enabled && expanded === item.canonical && (
                    <ManualWebhook
                      api={api}
                      platform={platform}
                      item={item}
                      connectionId={repos.connectionId}
                      url={repos.webhookUrl}
                      disabled={locked}
                    />
                  )}
                </li>
              ))}
            </ul>
          )}
          {repos.truncated && (
            <Button disabled={locked} loading={busy === 'more'} onClick={more}>
              加载更多仓库
            </Button>
          )}
        </div>
      )}
    </>
  );
}
export function ModelForm({ api, initial, onSaved }) {
  const [model, setModel] = useState(initial),
    [key, setKey] = useState('');
  const op = useSettings(api, '/api/admin/model', (r) => {
    setModel(r);
    setKey('');
    onSaved?.(r);
  });
  return (
    <form
      onSubmit={(e) => {
        const mode = actions(e);
        void op.run(mode, {
          baseUrl: model.baseUrl.trim(),
          modelId: model.modelId.trim(),
          apiKey: key,
        });
      }}
      onChange={op.clear}
    >
      <Field id="base-url" label="服务地址">
        <Input
          id="base-url"
          type="url"
          required
          value={model.baseUrl || ''}
          placeholder="https://api.example.com/v1"
          onChange={(e) => setModel({ ...model, baseUrl: e.target.value })}
        />
      </Field>
      <Field id="model-id" label="模型 ID">
        <Input
          id="model-id"
          required
          value={model.modelId || ''}
          placeholder="供应商提供的模型标识"
          onChange={(e) => setModel({ ...model, modelId: e.target.value })}
        />
      </Field>
      <Field
        id="api-key"
        label="API Key"
        hintSuccess={model.configured}
        hint={
          model.configured
            ? '已保存 · 尾号 ' + model.apiKeySuffix + '。留空保留原密钥。'
            : '保存后仅显示密钥尾号。'
        }
      >
        <Input
          id="api-key"
          aria-describedby="api-key-hint"
          type="password"
          required={!model.configured}
          autoComplete="new-password"
          value={key}
          onChange={(e) => setKey(e.target.value)}
          placeholder={model.configured ? '输入新密钥以替换' : '输入模型密钥'}
        />
      </Field>
      <Buttons busy={op.busy} testText="测试连通" />
      <Note value={op.note} />
    </form>
  );
}
export function NotificationForm({ api, initial, onSaved }) {
  const [config, setConfig] = useState(initial),
    [smtpPassword, setSmtpPassword] = useState(''),
    [clearPassword, setClearPassword] = useState(false);
  const op = useSettings(api, '/api/admin/notification', (r) => {
    setConfig(r);
    setSmtpPassword('');
    setClearPassword(false);
    onSaved?.(r);
  });
  const smtp = config.smtp;
  const updateSmtp = (field, value) =>
    setConfig((current) => ({
      ...current,
      smtp: { ...current.smtp, [field]: value },
    }));
  return (
    <form
      onSubmit={(e) => {
        const mode = actions(e);
        void op.run(mode, {
          method: 'EMAIL',
          recipient: (config.recipient || '').trim(),
          smtp: {
            host: smtp.host.trim(),
            port: Number(smtp.port),
            from: smtp.from.trim(),
            username: smtp.username.trim(),
            security: smtp.security,
            password: smtpPassword,
            clearPassword,
          },
        });
      }}
      onChange={op.clear}
    >
      {!smtp.configured && (
        <div className="channel-note">
          <b>尚未配置发件服务</b>
          <p>邮件通知现在发不出去。请填写下方的 SMTP 信息并保存。</p>
        </div>
      )}
      <Field id="recipient" label="收件邮箱">
            <Input
              type="email"
              id="recipient"
              required
              value={config.recipient || ''}
              onChange={(e) =>
                setConfig({ ...config, recipient: e.target.value })
              }
            />
          </Field>
          <fieldset className="smtp-settings">
            <legend>发件服务</legend>
            <div className="smtp-server-row">
              <Field id="smtp-host" label="SMTP 服务器">
                <Input
                  id="smtp-host"
                  required
                  value={smtp.host}
                  autoComplete="off"
                  placeholder="smtp.example.com"
                  onChange={(e) => updateSmtp('host', e.target.value)}
                />
              </Field>
              <Field id="smtp-port" label="端口">
                <Input
                  id="smtp-port"
                  type="number"
                  min={1}
                  max={65535}
                  step={1}
                  required
                  value={smtp.port}
                  onChange={(e) => updateSmtp('port', e.target.value)}
                />
              </Field>
            </div>
            <fieldset>
              <legend>连接安全</legend>
              <Radio.Group
                value={smtp.security}
                onChange={(e) => updateSmtp('security', e.target.value)}
                aria-describedby="smtp-security-hint"
              >
                <Radio value="STARTTLS">STARTTLS</Radio>
                <Radio value="TLS">TLS</Radio>
              </Radio.Group>
              <p id="smtp-security-hint" className="smtp-hint">
                STARTTLS 常用 587，TLS 常用 465；请按邮件服务商要求设置端口。
              </p>
            </fieldset>
            <Field id="smtp-from" label="发件邮箱">
              <Input
                id="smtp-from"
                type="email"
                required
                value={smtp.from}
                onChange={(e) => updateSmtp('from', e.target.value)}
              />
            </Field>
            <Field
              id="smtp-username"
              label="SMTP 账号"
              hint="按服务商要求填写；无认证的 SMTP 服务可留空。"
            >
              <Input
                id="smtp-username"
                aria-describedby="smtp-username-hint"
                autoComplete="off"
                value={smtp.username}
                onChange={(e) => updateSmtp('username', e.target.value)}
              />
            </Field>
            <Field
              id="smtp-password"
              label="密码或授权码"
              hintSuccess={smtp.passwordConfigured}
              hint={
                smtp.passwordConfigured
                  ? '已设置。留空保留原密码或授权码。'
                  : '按服务商要求填写；无认证的 SMTP 服务可留空。'
              }
            >
              <Input
                id="smtp-password"
                aria-describedby="smtp-password-hint"
                type="password"
                autoComplete="new-password"
                value={smtpPassword}
                disabled={clearPassword}
                onChange={(e) => setSmtpPassword(e.target.value)}
                placeholder={smtp.passwordConfigured ? '输入新密码以替换' : ''}
              />
            </Field>
            {smtp.passwordConfigured && (
              <Checkbox
                checked={clearPassword}
                onChange={(e) => {
                  setClearPassword(e.target.checked);
                  if (e.target.checked) setSmtpPassword('');
                }}
              >
                清除已保存的 SMTP 密码或授权码
              </Checkbox>
            )}
          </fieldset>
      <Buttons
        busy={op.busy}
        testText="发送测试通知"
      />
      <Note value={op.note} />
    </form>
  );
}

export function WebhookNotificationForm({ api, initial, onSaved }) {
  const [config, setConfig] = useState(() => initialWebhookNotification(initial)),
    [secret, setSecret] = useState(''),
    [clearSecret, setClearSecret] = useState(false);
  const op = useSettings(api, '/api/admin/notification/webhook', (r) => {
    setConfig(r);
    setSecret('');
    setClearSecret(false);
    onSaved?.(r);
  });
  const authType = config.authType || 'STANDARD_WEBHOOKS';
  const needsSecret = authType !== 'NONE';
  return (
    <form
      onSubmit={(e) => {
        const mode = actions(e);
        void op.run(mode, {
          enabled: Boolean(config.enabled),
          url: (config.url || '').trim(),
          authType,
          secret,
          clearSecret,
          includeEvidence: Boolean(config.includeEvidence),
        });
      }}
      onChange={op.clear}
    >
      <div className="switch-row">
        <div>
          <b>启用 Webhook 通知</b>
        </div>
        <Switch
          checked={Boolean(config.enabled)}
          aria-label="启用 Webhook 通知"
          onChange={(checked) => setConfig({ ...config, enabled: checked })}
        />
      </div>
      <Field
        id="webhook-notify-url"
        label="Webhook 接收地址"
        hint="在 Grok Bot 的 Automations / Routines 中新建 Webhook 触发器即可获取 HTTPS 接收地址。"
      >
        <Input
          id="webhook-notify-url"
          aria-describedby="webhook-notify-url-hint"
          type="url"
          required={Boolean(config.enabled)}
          value={config.url || ''}
          autoComplete="off"
          placeholder="https://api.grok.com/v1/automations/webhook/..."
          onChange={(e) => setConfig({ ...config, url: e.target.value })}
        />
      </Field>
      <fieldset>
        <legend>鉴权方式</legend>
        <Radio.Group
          value={authType}
          onChange={(e) => {
            setConfig({ ...config, authType: e.target.value });
            if (e.target.value === 'NONE') setSecret('');
          }}
          aria-describedby="webhook-auth-hint"
        >
          <Radio value="STANDARD_WEBHOOKS">Standard Webhooks（whsec_ 签名）</Radio>
          <Radio value="BEARER">Bearer Token</Radio>
          <Radio value="NONE">无鉴权</Radio>
        </Radio.Group>
        <p id="webhook-auth-hint" className="smtp-hint">
          {authType === 'STANDARD_WEBHOOKS'
            ? '发送 webhook-id、webhook-timestamp 与 webhook-signature（v1,HMAC-SHA256），适配官方 Grok Bot 自动化触发器。'
            : authType === 'BEARER'
              ? '发送 Authorization: Bearer <密钥> 请求头。'
              : '不附加鉴权请求头，仅建议用于带私有令牌参数的受控地址。'}
        </p>
      </fieldset>
      {needsSecret && (
        <>
          <Field
            id="webhook-notify-secret"
            label={authType === 'STANDARD_WEBHOOKS' ? 'Signing Secret' : 'Bearer Token'}
            hintSuccess={config.secretConfigured}
            hint={
              config.secretConfigured
                ? '已保存' +
                  (config.secretSuffix ? ' · 尾号 ' + config.secretSuffix : '') +
                  '。留空保留原密钥。'
                : authType === 'STANDARD_WEBHOOKS'
                  ? '填写 Grok Bot 生成的 whsec_ 开头密钥（保存后加密存储）。'
                  : '填写接收端要求的 Bearer 密钥（保存后加密存储）。'
            }
          >
            <Input
              id="webhook-notify-secret"
              aria-describedby="webhook-notify-secret-hint"
              type="password"
              required={Boolean(config.enabled) && !config.secretConfigured}
              autoComplete="new-password"
              disabled={clearSecret}
              value={secret}
              onChange={(e) => setSecret(e.target.value)}
              placeholder={
                config.secretConfigured
                  ? '输入新密钥以替换'
                  : authType === 'STANDARD_WEBHOOKS'
                    ? 'whsec_...'
                    : '输入 Bearer Token'
              }
            />
          </Field>
          {config.secretConfigured && (
            <Checkbox
              checked={clearSecret}
              onChange={(e) => {
                setClearSecret(e.target.checked);
                if (e.target.checked) setSecret('');
              }}
            >
              清除已保存的 Webhook 密钥
            </Checkbox>
          )}
        </>
      )}
      <div className="field">
        <Checkbox
          checked={Boolean(config.includeEvidence)}
          onChange={(e) =>
            setConfig({ ...config, includeEvidence: e.target.checked })
          }
        >
          推送内容包含问题代码证据行（默认关闭，关闭时仅推问题描述与修改建议）
        </Checkbox>
      </div>
      <Buttons busy={op.busy} testText="发送测试通知" />
      <Note value={op.note} />
    </form>
  );
}
