import React, { useState } from 'react';
import { Button, Checkbox, Input, Radio } from 'antd';
import { Field, Note } from './common.jsx';
import { randomSecret } from './github.js';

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
export function GithubForm({ api, initial }) {
  const [config, setConfig] = useState(initial),
    [token, setToken] = useState(''),
    [secret, setSecret] = useState(''),
    [reveal, setReveal] = useState(false);
  const op = useSettings(api, '/api/admin/github', (r) => {
    setConfig(r);
    setToken('');
    setSecret('');
    setReveal(false);
  });
  return (
    <form
      onSubmit={(e) => {
        e.preventDefault();
        void op.run('save', { token: token.trim(), webhookSecret: secret.trim() });
      }}
      onChange={op.clear}
    >
      <Field
        id="github-token"
        label="GitHub 令牌"
        hintSuccess={config.tokenConfigured}
        hint={
          config.tokenConfigured
            ? '已保存' + (config.tokenSuffix ? ' · 尾号 ' + config.tokenSuffix : '') + '。留空保留原令牌。'
            : '你自己的 Fine-grained 令牌，需能访问要评审的仓库（Contents 只读、Pull requests 读写）。保存后不再显示。'
        }
      >
        <Input
          id="github-token"
          aria-describedby="github-token-hint"
          type="password"
          required={!config.tokenConfigured}
          autoComplete="new-password"
          value={token}
          onChange={(e) => setToken(e.target.value)}
          placeholder={config.tokenConfigured ? '输入新令牌以替换' : '输入 GitHub 令牌'}
        />
      </Field>
      <Field
        id="webhook-secret"
        label="Webhook Secret"
        hintSuccess={config.secretConfigured}
        hint={
          config.secretConfigured
            ? '已保存。留空保留原 Secret；更换后要同步改 GitHub webhook 里的 Secret。'
            : '自己定一串 8 位以上的随机字符，GitHub webhook 里填同样的值。保存后不再显示，可点“随机生成”并先复制。'
        }
      >
        <Input
          id="webhook-secret"
          aria-describedby="webhook-secret-hint"
          type={reveal ? 'text' : 'password'}
          required={!config.secretConfigured}
          autoComplete="new-password"
          value={secret}
          onChange={(e) => setSecret(e.target.value)}
          placeholder={config.secretConfigured ? '输入新 Secret 以替换' : '输入 Webhook Secret'}
          addonAfter={
            <Button
              type="link"
              size="small"
              htmlType="button"
              onClick={() => {
                setSecret(randomSecret((bytes) => crypto.getRandomValues(bytes)));
                setReveal(true);
                op.clear();
              }}
            >
              随机生成
            </Button>
          }
        />
      </Field>
      <Buttons busy={op.busy} />
      <Note value={op.note} />
    </form>
  );
}
export function GitlabForm({ api, initial }) {
  const [config, setConfig] = useState(initial),
    [url, setUrl] = useState(''),
    [token, setToken] = useState(''),
    [secret, setSecret] = useState(''),
    [reveal, setReveal] = useState(false);
  const op = useSettings(api, '/api/admin/gitlab', (r) => {
    setConfig(r);
    setUrl('');
    setToken('');
    setSecret('');
    setReveal(false);
  });
  return (
    <form
      onSubmit={(e) => {
        e.preventDefault();
        void op.run('save', {
          url: url.trim(),
          token: token.trim(),
          webhookSecret: secret.trim(),
        });
      }}
      onChange={op.clear}
    >
      <Field
        id="gitlab-url"
        label="GitLab 地址"
        hint="留空保留当前地址。自建实例填写 HTTPS 根地址。更换实例时，请同时填写该实例的新令牌和新 Webhook Secret。"
      >
        <Input
          id="gitlab-url"
          aria-describedby="gitlab-url-hint"
          type="url"
          value={url}
          onChange={(e) => setUrl(e.target.value)}
          placeholder="https://gitlab.com"
        />
      </Field>
      <Field
        id="gitlab-token"
        label="GitLab 令牌"
        hintSuccess={config.tokenConfigured}
        hint={
          config.tokenConfigured
            ? '已保存' + (config.tokenSuffix ? ' · 尾号 ' + config.tokenSuffix : '') + '。留空保留原令牌。'
            : '个人或项目访问令牌（需 api 与 read_repository 权限）。保存后不再显示。'
        }
      >
        <Input
          id="gitlab-token"
          aria-describedby="gitlab-token-hint"
          type="password"
          autoComplete="new-password"
          value={token}
          onChange={(e) => setToken(e.target.value)}
          placeholder={config.tokenConfigured ? '输入新令牌以替换' : '输入 GitLab 令牌'}
        />
      </Field>
      <Field
        id="gitlab-webhook-secret"
        label="Webhook Secret"
        hintSuccess={config.secretConfigured}
        hint={
          config.secretConfigured
            ? '已保存。留空保留原 Secret；更换后要同步改 GitLab webhook 里的 Secret token。'
            : '8 位以上随机字符，与 GitLab webhook 的 Secret token 一致。可点“随机生成”并先复制。'
        }
      >
        <Input
          id="gitlab-webhook-secret"
          aria-describedby="gitlab-webhook-secret-hint"
          type={reveal ? 'text' : 'password'}
          autoComplete="new-password"
          value={secret}
          onChange={(e) => setSecret(e.target.value)}
          placeholder={config.secretConfigured ? '输入新 Secret 以替换' : '输入 Webhook Secret'}
          addonAfter={
            <Button
              type="link"
              size="small"
              htmlType="button"
              onClick={() => {
                setSecret(randomSecret((bytes) => crypto.getRandomValues(bytes)));
                setReveal(true);
                op.clear();
              }}
            >
              随机生成
            </Button>
          }
        />
      </Field>
      <Buttons busy={op.busy} />
      <Note value={op.note} />
    </form>
  );
}
export function ModelForm({ api, initial }) {
  const [model, setModel] = useState(initial),
    [key, setKey] = useState('');
  const op = useSettings(api, '/api/admin/model', (r) => {
    setModel(r);
    setKey('');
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
export function NotificationForm({ api, initial }) {
  const [config, setConfig] = useState(initial),
    [smtpPassword, setSmtpPassword] = useState(''),
    [clearPassword, setClearPassword] = useState(false);
  const op = useSettings(api, '/api/admin/notification', (r) => {
    setConfig(r);
    setSmtpPassword('');
    setClearPassword(false);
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
export function RepositoryForm({ api, initial }) {
  const [text, setText] = useState(initial.repositories.join('\n'));
  const op = useSettings(api, '/api/admin/repositories', (r) =>
    setText(r.repositories.join('\n')),
  );
  const names = text
    .split(/[\s,，]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  return (
    <form
      onSubmit={(e) => {
        e.preventDefault();
        void op.run('save', { repositories: names });
      }}
      onChange={op.clear}
    >
      <Field
        id="repositories"
        label="仓库全名（GitHub：owner/repo；GitLab：gitlab:group/project，每行一个）"
        hint={'已填写 ' + names.length + ' 个，最多 100 个。GitLab 支持多级子组；保存后下一次 PR/MR 事件起生效。'}
      >
        <Input.TextArea
          id="repositories"
          aria-describedby="repositories-hint"
          rows={4}
          value={text}
          onChange={(e) => setText(e.target.value)}
          placeholder={'your-org/your-repo\ngitlab:group/sub-group/project'}
        />
      </Field>
      <Buttons busy={op.busy} />
      <Note value={op.note} />
    </form>
  );
}
