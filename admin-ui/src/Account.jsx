import React, { useState } from 'react';
import { Button, Input, Modal, Radio } from 'antd';
import { Field, Note } from './common.jsx';
import { changePasswordProblem, registerProblem, registerTypes, usernameProblem } from './account.js';

const TYPES = {
  PERSONAL: { label: '个人', intro: '创建个人空间，模型、平台与通知独立配置。' },
  CREATE_TEAM: { label: '创建团队', intro: '成为团队管理员，一次配置、邀请成员共用。' },
  JOIN_TEAM: { label: '加入团队', intro: '凭管理员邀请码加入，直接使用团队配置。' },
};

export function PasswordField({ id, label, hint, placeholder, value, onChange, autoComplete = 'new-password', autoFocus }) {
  return (
    <Field id={id} label={label} hint={hint}>
      <Input.Password
        id={id}
        autoComplete={autoComplete}
        autoFocus={autoFocus}
        required
        placeholder={placeholder}
        value={value}
        onChange={(event) => onChange(event.target.value)}
        aria-describedby={hint ? id + '-hint' : undefined}
      />
    </Field>
  );
}

export function RegisterForm({ api, options, invite, onRegistered, onCancel }) {
  const types = registerTypes(options);
  const [form, setForm] = useState({
    type: invite ? 'JOIN_TEAM' : types[0],
    teamName: '',
    inviteCode: invite,
    phone: '',
    username: '',
    password: '',
    confirm: '',
  });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);
  const showError = (text) => setError(text ? { kind: 'error', text, at: Date.now() } : null);
  const [usernameTouched, setUsernameTouched] = useState(false);
  const set = (key) => (value) => setForm((previous) => ({ ...previous, [key]: value }));
  const usernameIssue = usernameTouched ? usernameProblem(form.username) : null;

  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    const problem = registerProblem(form);
    if (problem) {
      const nameIssue = usernameProblem(form.username);
      if (problem === nameIssue) {
        setUsernameTouched(true);
        setError(null);
      } else {
        showError(problem);
      }
      return;
    }
    setError(null);
    setBusy(true);
    try {
      await api.post('/api/auth/register', {
        type: form.type,
        teamName: form.type === 'CREATE_TEAM' ? form.teamName.trim() : undefined,
        inviteCode: form.type === 'JOIN_TEAM' ? form.inviteCode.trim() : undefined,
        phone: form.phone.trim(),
        username: form.username.trim(),
        password: form.password,
      });
      onRegistered(await api.get('/api/auth/session'));
    } catch (failure) {
      showError(failure.message);
      setBusy(false);
    }
  }

  return (
    <>
      <h2>注册账号</h2>
      <p className="sub">{TYPES[form.type].intro}</p>
      <form onSubmit={submit} noValidate>
        {types.length > 1 && (
          <Radio.Group
            className="register-types"
            aria-label="注册方式"
            optionType="button"
            value={form.type}
            onChange={(event) => {
              setError(null);
              set('type')(event.target.value);
            }}
            options={types.map((type) => ({ value: type, label: TYPES[type].label }))}
          />
        )}
        {form.type === 'CREATE_TEAM' && (
          <Field id="register-team" label="团队名称">
            <Input
              id="register-team"
              required
              maxLength={30}
              placeholder="例如：基础架构组（2–30 字）"
              value={form.teamName}
              onChange={(event) => set('teamName')(event.target.value)}
            />
          </Field>
        )}
        {form.type === 'JOIN_TEAM' && (
          <Field id="register-invite" label="邀请码" hint="由团队管理员生成，7 天内有效，有效期内可供多人使用。">
            <Input
              id="register-invite"
              className="mono"
              autoComplete="off"
              required
              maxLength={40}
              placeholder="XXXX-XXXX-XXXX-XXXX"
              value={form.inviteCode}
              onChange={(event) => set('inviteCode')(event.target.value)}
              aria-describedby="register-invite-hint"
            />
          </Field>
        )}
          <Field id="register-phone" label="手机号">
            <Input
              id="register-phone"
              type="tel"
              inputMode="numeric"
              autoComplete="tel"
              autoFocus
              required
              maxLength={11}
              placeholder="11 位手机号"
              value={form.phone}
              onChange={(event) => set('phone')(event.target.value)}
            />
          </Field>
          <Field
            id="register-username"
            label="用户名"
            hint={usernameIssue}
            hintError={Boolean(usernameIssue)}
          >
            <Input
              id="register-username"
              autoComplete="username"
              required
              maxLength={20}
              status={usernameIssue ? 'error' : undefined}
              placeholder="2–20 个字符"
              value={form.username}
              onChange={(event) => set('username')(event.target.value)}
              onBlur={() => setUsernameTouched(true)}
              aria-describedby={usernameIssue ? 'register-username-hint' : undefined}
              aria-invalid={usernameIssue ? true : undefined}
            />
          </Field>
          <PasswordField id="register-password" label="密码" placeholder="至少 8 个字符" value={form.password} onChange={set('password')} />
          <PasswordField id="register-confirm" label="确认密码" placeholder="再次输入密码" value={form.confirm} onChange={set('confirm')} />
        <p className="register-notice">
          注册会收集你的手机号，加密保存。评审时，改动的代码会发送给
          {form.type === 'JOIN_TEAM' ? '团队管理员' : '你自己'}配置的模型服务。
        </p>
        <Button type="primary" htmlType="submit" block size="large" loading={busy}>
          注册并进入
        </Button>
        <Note value={error} />
      </form>
      <p className="login-switch">
        已有账号？
        <Button type="link" onClick={onCancel}>
          返回登录
        </Button>
      </p>
    </>
  );
}

export function PasswordForm({ api, username, currentLabel = '当前密码', submitText = '修改密码', onChanged }) {
  const [form, setForm] = useState({ current: '', next: '', confirm: '' });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);
  const showError = (text) => setError(text ? { kind: 'error', text, at: Date.now() } : null);
  const set = (key) => (value) => setForm((previous) => ({ ...previous, [key]: value }));

  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    const problem = changePasswordProblem(form, username);
    showError(problem);
    if (problem) return;
    setBusy(true);
    try {
      await api.post('/api/auth/password', { currentPassword: form.current, newPassword: form.next });
      onChanged(await api.get('/api/auth/session'));
    } catch (failure) {
      showError(failure.message);
      setBusy(false);
    }
  }

  return (
    <form onSubmit={submit} noValidate>
      <PasswordField id="password-current" label={currentLabel} autoComplete="current-password" autoFocus value={form.current} onChange={set('current')} />
      <PasswordField id="password-next" label="新密码" hint="至少 8 个字符。" value={form.next} onChange={set('next')} />
      <PasswordField id="password-confirm" label="确认新密码" value={form.confirm} onChange={set('confirm')} />
      <Button type="primary" htmlType="submit" block loading={busy}>
        {submitText}
      </Button>
      <Note value={error} />
    </form>
  );
}

function DeleteForm({ api, team, onDeleted }) {
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);
  const showError = (text) => setError(text ? { kind: 'error', text, at: Date.now() } : null);

  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    if (!password) {
      showError('请填写当前密码。');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await api.delete('/api/auth/account', { currentPassword: password });
      onDeleted();
    } catch (failure) {
      showError(failure.message);
      setBusy(false);
    }
  }

  return (
    <form onSubmit={submit} noValidate>
      <p className="account-warning">
        {team
          ? '账号会立即删除，不能恢复。团队的配置和评审记录不受影响。'
          : '你的配置、规则和全部评审记录都会删除，不能恢复。请先到「代码平台与仓库」关闭评审仓库，否则代码平台上的 Webhook 会留下来，需要手动删除。'}
      </p>
      <PasswordField id="delete-password" label="当前密码" autoComplete="current-password" autoFocus value={password} onChange={setPassword} />
      <Button danger type="primary" htmlType="submit" block loading={busy}>
        永久注销账号
      </Button>
      <Note value={error} />
    </form>
  );
}

export function AccountDialog({ api, session, open, onClose, onSession, onDeleted }) {
  const [deleting, setDeleting] = useState(false);
  const close = () => {
    setDeleting(false);
    onClose();
  };
  return (
    <Modal
      open={open}
      title={deleting ? '注销账号' : '修改密码'}
      footer={null}
      onCancel={close}
      destroyOnHidden
      width={420}
    >
      {deleting ? (
        <DeleteForm api={api} team={session.team} onDeleted={onDeleted} />
      ) : (
        <>
          <p className="sub account-tip">修改后，该账号在其他浏览器的登录会立即失效。</p>
          <PasswordForm
            api={api}
            username={session.username}
            onChanged={(next) => {
              onSession(next);
              close();
            }}
          />
        </>
      )}
      <p className="login-switch">
        <Button type="link" danger={!deleting} onClick={() => setDeleting(!deleting)}>
          {deleting ? '返回修改密码' : '注销账号'}
        </Button>
      </p>
    </Modal>
  );
}
