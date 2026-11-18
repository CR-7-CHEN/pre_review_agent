import React, { useState } from 'react';
import { Button, Checkbox, Input, Radio } from 'antd';
import { Field, Note } from './common.jsx';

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
    [webhook, setWebhook] = useState(''),
    [secret, setSecret] = useState(''),
    [clear, setClear] = useState(false),
    [smtpPassword, setSmtpPassword] = useState(''),
    [clearPassword, setClearPassword] = useState(false);
  const op = useSettings(api, '/api/admin/notification', (r) => {
    setConfig(r);
    setWebhook('');
    setSecret('');
    setClear(false);
    setSmtpPassword('');
    setClearPassword(false);
  });
  const method = config.method;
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
          method,
          ...(method === 'EMAIL'
            ? {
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
              }
            : method === 'FEISHU'
              ? {
                  webhookUrl: webhook.trim(),
                  signingSecret: secret,
                  clearSigningSecret: clear,
                }
              : {}),
        });
      }}
      onChange={op.clear}
    >
      <fieldset>
        <legend>通知渠道</legend>
        <Radio.Group
          value={method}
          onChange={(e) => setConfig({ ...config, method: e.target.value })}
          className="channels"
        >
          <Radio value="FEISHU">飞书机器人</Radio>
          <Radio value="EMAIL">邮件</Radio>
        </Radio.Group>
      </fieldset>
      {method !== 'FEISHU' && method !== 'EMAIL' && (
        <div className="channel-note">
          <b>尚未配置通知</b>
          <p>评审结果不会主动提醒你。请选择飞书机器人或邮件，填写后保存。</p>
        </div>
      )}
      {method === 'FEISHU' && (
        <>
          <Field
            id="webhook"
            label="机器人 Webhook 地址"
            hint={
              config.webhookConfigured
                ? '已保存，留空保留原地址。'
                : '地址保存后不再显示。'
            }
          >
            <Input
              id="webhook"
              aria-describedby="webhook-hint"
              type="password"
              required={!config.webhookConfigured}
              autoComplete="new-password"
              value={webhook}
              onChange={(e) => setWebhook(e.target.value)}
              placeholder="输入飞书机器人地址"
            />
          </Field>
          <Field
            id="sign"
            label="签名密钥（可选）"
            hint={
              config.signingSecretConfigured ? '已保存，留空保留原签名。' : null
            }
          >
            <Input
              id="sign"
              type="password"
              autoComplete="new-password"
              disabled={clear}
              value={secret}
              onChange={(e) => setSecret(e.target.value)}
              placeholder="输入签名密钥"
            />
          </Field>
          {config.signingSecretConfigured && (
            <Checkbox
              checked={clear}
              onChange={(e) => {
                setClear(e.target.checked);
                if (e.target.checked) setSecret('');
              }}
            >
              清除已保存的签名密钥
            </Checkbox>
          )}
        </>
      )}
      {method === 'EMAIL' && (
        <>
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
        </>
      )}
      <Buttons
        busy={op.busy}
        testText={method === 'FEISHU' || method === 'EMAIL' ? '发送测试通知' : null}
        disabled={method !== 'FEISHU' && method !== 'EMAIL'}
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
        label="仓库全名（owner/repo，每行一个）"
        hint={'已填写 ' + names.length + ' 个，最多 100 个。保存后下一次 PR 事件起生效。'}
      >
        <Input.TextArea
          id="repositories"
          aria-describedby="repositories-hint"
          rows={4}
          value={text}
          onChange={(e) => setText(e.target.value)}
          placeholder={'your-name/your-repo\nyour-org/another-repo'}
        />
      </Field>
      <Buttons busy={op.busy} />
      <Note value={op.note} />
    </form>
  );
}
