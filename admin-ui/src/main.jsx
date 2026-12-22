import React, { lazy, Suspense, useEffect, useMemo, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { Button, ConfigProvider, Input, Tabs, theme } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import { createApi } from './api.js';
import { createTokens, darkColors, lightColors } from './theme.js';
import { Brand, Field, Load, Note, Panel, StatusPill, useLoad } from './common.jsx';
import {
  ModelForm,
  NotificationForm,
  PlatformForm,
  WebhookNotificationForm,
} from './Settings.jsx';
import Rules from './Rules.jsx';
import { AccountDialog, PasswordForm, RegisterForm } from './Account.jsx';
import { inviteFromHash, registerTypes } from './account.js';
import './style.css';

const Reviews = lazy(() => import('./Reviews.jsx'));
const Verifications = lazy(() => import('./Verifications.jsx'));
const Users = lazy(() => import('./Users.jsx'));
const Members = lazy(() => import('./Members.jsx'));

const THEME_STORAGE_KEY = 'pr-review-theme';

function readInitialTheme() {
  try {
    const saved = window.localStorage.getItem(THEME_STORAGE_KEY);
    return saved === 'dark' ? 'dark' : 'light';
  } catch {
    return 'light';
  }
}

function ThemeToggle({ mode, onToggle }) {
  return (
    <Button
      size="small"
      className="theme-toggle"
      onClick={onToggle}
      aria-label={mode === 'dark' ? '切换为浅色主题' : '切换为深色主题'}
    >
      {mode === 'dark' ? '浅色' : '深色'}
    </Button>
  );
}

function Login({ api, onLogin, notice, mode, onToggleTheme }) {
  const [user, setUser] = useState(''),
    [pass, setPass] = useState(''),
    [busy, setBusy] = useState(false),
    [error, setError] = useState(null),
    [options, setOptions] = useState({}),
    [invite] = useState(() => inviteFromHash(window.location.hash)),
    [registering, setRegistering] = useState(Boolean(invite));
  useEffect(() => {
    let current = true;
    // 读不到时只是不显示注册入口，不影响登录
    api
      .get('/api/auth/options')
      .then((result) => current && setOptions(result))
      .catch(() => {});
    return () => {
      current = false;
    };
  }, [api]);
  async function submit(e) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await api.login(user, pass);
      setPass('');
      onLogin(await api.get('/api/auth/session'));
    } catch (err) {
      setError(err.message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="login-shell">
      <div className="login-topbar">
        <Brand />
        <ThemeToggle mode={mode} onToggle={onToggleTheme} />
      </div>
      <main className="login">
        <div className="login-intro">
          <span className="login-eyebrow">CODE REVIEW CONSOLE</span>
          <h1>
            把团队评审规则
            <br />
            落实到每次改动。
          </h1>
          <p className="intro-copy">
            多子智能体只读分析 PR / MR 改动，附带行级证据回写评论；集中管理仓库白名单、模型配置与评审记录。
          </p>
          <ul className="login-highlights">
            <li>支持 GitHub PR 与 GitLab MR 统一接入</li>
            <li>规则 Markdown 独立维护，支持仓库级专属规则</li>
            <li>所有凭据经主密钥 AES-GCM 加密存储</li>
          </ul>
        </div>
        <section className="login-panel">
          {registering ? (
            <RegisterForm
              api={api}
              options={options}
              invite={invite}
              onRegistered={onLogin}
              onCancel={() => setRegistering(false)}
            />
          ) : (
            <>
              <h2>登录管理台</h2>
              <p className="sub">{options.accounts ? '使用手机号或用户名登录。' : '使用部署时设置的管理员账号登录。'}</p>
              <form onSubmit={submit}>
                <Field id="username" label={options.accounts ? '手机号或用户名' : '用户名'}>
                  <Input
                    id="username"
                    autoComplete="username"
                    autoFocus
                    required
                    value={user}
                    onChange={(e) => setUser(e.target.value)}
                    placeholder={options.accounts ? '输入手机号或用户名' : '输入管理员用户名'}
                  />
                </Field>
                <Field id="login-pass" label="密码">
                  <Input
                    id="login-pass"
                    type="password"
                    autoComplete="current-password"
                    required
                    value={pass}
                    onChange={(e) => setPass(e.target.value)}
                    placeholder="输入密码"
                  />
                </Field>
                <Button
                  type="primary"
                  htmlType="submit"
                  block
                  size="large"
                  loading={busy}
                >
                  登录
                </Button>
                <Note
                  value={
                    error
                      ? { kind: 'error', text: error }
                      : notice
                        ? { kind: 'warning', text: notice }
                        : null
                  }
                />
              </form>
              {registerTypes(options).length > 0 && (
                <p className="login-switch">
                  {options.registration ? '还没有账号？' : '有团队邀请码？'}
                  <Button type="link" onClick={() => setRegistering(true)}>
                    {options.registration ? '注册' : '加入团队'}
                  </Button>
                </p>
              )}
            </>
          )}
        </section>
      </main>
    </div>
  );
}

function ForcedPassword({ api, session, onSession, onLogout, mode, onToggleTheme }) {
  return (
    <div className="login-shell">
      <div className="login-topbar">
        <Brand />
        <ThemeToggle mode={mode} onToggle={onToggleTheme} />
      </div>
      <main className="forced-password">
        <section className="login-panel">
          <h2>设置新密码</h2>
          <p className="sub">你正在使用临时密码，设置新密码后才能继续。</p>
          <PasswordForm
            api={api}
            username={session.username}
            currentLabel="临时密码"
            submitText="保存并进入"
            onChanged={onSession}
          />
          <p className="login-switch">
            <Button
              type="link"
              onClick={async () => {
                await api.logout().catch(() => {});
                onLogout();
              }}
            >
              退出登录
            </Button>
          </p>
        </section>
      </main>
    </div>
  );
}

function OverviewCard({ label, value, detail, tone, onClick }) {
  return (
    <button type="button" className="overview-card" onClick={onClick}>
      <div className="overview-card-head">
        <span className="overview-label">{label}</span>
        <StatusPill tone={tone}>{value}</StatusPill>
      </div>
      <p className="overview-detail">{detail}</p>
    </button>
  );
}

function Workspace({ api, session, onSession, onLogout, mode, onToggleTheme }) {
  const [accountOpen, setAccountOpen] = useState(false);
  // 只决定界面显示什么，权限由后端判断
  const readOnly = !session.admin;
  const [nav, setNav] = useState('reviews');
  const [settingsTab, setSettingsTab] = useState('platforms');
  const [rulesDirty, setRulesDirty] = useState(false);

  const github = useLoad(api, '/api/admin/github'),
    gitlab = useLoad(api, '/api/admin/gitlab'),
    model = useLoad(api, '/api/admin/model'),
    notification = useLoad(api, '/api/admin/notification'),
    webhookNotification = useLoad(api, '/api/admin/notification/webhook'),
    repositories = useLoad(api, '/api/admin/repositories');

  const [busy, setBusy] = useState(false),
    [error, setError] = useState(null);

  const logout = async () => {
    if (
      rulesDirty &&
      !window.confirm('评审规范有未保存草稿，退出将丢弃这些内容。确定退出？')
    )
      return;
    setBusy(true);
    setError(null);
    try {
      await api.logout();
      onLogout();
    } catch (e) {
      setError(e.message);
    } finally {
      setBusy(false);
    }
  };

  const ghReady = Boolean(github.data?.tokenConfigured);
  const glReady = Boolean(gitlab.data?.tokenConfigured);
  const platformReady = ghReady || glReady;
  const platformText =
    ghReady && glReady
      ? 'GitHub · GitLab'
      : ghReady
        ? 'GitHub 已连接'
        : glReady
          ? 'GitLab 已连接'
          : '待接入';

  const modelReady = Boolean(model.data?.configured);
  const repoCount = repositories.data?.repositories?.length || 0;
  const emailReady = Boolean(
    notification.data?.method === 'EMAIL' &&
      notification.data?.smtp?.configured,
  );
  const webhookReady = Boolean(webhookNotification.data?.configured);
  const notifyReady = emailReady || webhookReady;
  const notifySummary =
    emailReady && webhookReady
      ? '邮件 · Webhook'
      : webhookReady
        ? 'Webhook 已启用'
        : emailReady
          ? '邮件已启用'
          : '未开启';
  const notifyDetail =
    emailReady && webhookReady
      ? [notification.data.recipient, '已接入 Grok Bot Webhook'].filter(Boolean).join(' · ')
      : webhookReady
        ? '已开启 Webhook 推送（Grok Bot）'
        : emailReady
          ? notification.data.recipient || '评审结果会发送到团队邮箱'
          : '可选配置，未开启不影响 PR 评论';
  const needsSetup =
    !readOnly &&
    !github.loading &&
    !model.loading &&
    !repositories.loading &&
    (!platformReady || !modelReady || repoCount === 0);

  const jumpSettings = (sub) => {
    setSettingsTab(sub);
    setNav('settings');
  };

  const navItems = [
    { key: 'reviews', label: '评审记录' },
    { key: 'verifications', label: '复查记录' },
    { key: 'rules', label: '评审规则', dot: rulesDirty ? 'warning' : null },
    { key: 'settings', label: '系统配置', dot: needsSetup ? 'accent' : null },
    ...(session.team && session.admin ? [{ key: 'members', label: '成员管理' }] : []),
    ...(session.operator ? [{ key: 'users', label: '用户管理' }] : []),
  ];

  const settingsMenu = [
    {
      key: 'platforms',
      label: '代码平台与仓库',
      hint: platformReady ? `${repoCount} 个仓库已启用` : '接入 GitHub / GitLab',
      tone: platformReady && repoCount > 0 ? 'success' : 'warning',
    },
    {
      key: 'model',
      label: '模型配置',
      hint: modelReady ? model.data.modelId : '尚未配置',
      tone: modelReady ? 'success' : 'warning',
    },
    {
      key: 'notification',
      label: '通知方式',
      hint: notifyReady ? notifySummary : '可选 · 未开启',
      tone: notifyReady ? 'success' : 'muted',
    },
  ];

  return (
    <>
      <header className="console-header">
        <div className="header-inner">
          <div className="header-left">
            <Brand />
            <nav className="top-nav" aria-label="主导航">
              {navItems.map((item) => (
                <button
                  key={item.key}
                  type="button"
                  className={
                    nav === item.key ? 'top-nav-item active' : 'top-nav-item'
                  }
                  aria-current={nav === item.key ? 'page' : undefined}
                  onClick={() => setNav(item.key)}
                >
                  {item.label}
                  {item.dot && (
                    <span
                      className={'nav-dot ' + item.dot}
                      aria-hidden="true"
                    />
                  )}
                </button>
              ))}
            </nav>
          </div>
          <div className="account">
            <ThemeToggle mode={mode} onToggle={onToggleTheme} />
            {session.selfManaged ? (
              <button
                type="button"
                className="account-name account-button"
                title={(session.team ? session.spaceName + ' · ' : '') + '修改密码或注销账号'}
                onClick={() => setAccountOpen(true)}
              >
                {session.username}
              </button>
            ) : (
              <span className="account-name">{session.username}</span>
            )}
            <Button size="small" onClick={logout} loading={busy}>
              退出
            </Button>
          </div>
        </div>
      </header>

      <AccountDialog
        api={api}
        session={session}
        open={accountOpen}
        onClose={() => setAccountOpen(false)}
        onSession={onSession}
        onDeleted={onLogout}
      />

      <main className="workspace">
        <Note value={error ? { kind: 'error', text: error } : null} />

        <div hidden={nav !== 'reviews'}>
          <section className="overview-grid" aria-label="系统概览">
            <OverviewCard
              label="代码平台"
              value={github.loading && gitlab.loading ? '读取中' : platformText}
              detail={
                platformReady
                  ? '点击管理平台令牌与自动 Webhook'
                  : '前往配置 GitHub 或 GitLab 令牌'
              }
              tone={platformReady ? 'success' : 'warning'}
              onClick={() => jumpSettings('platforms')}
            />
            <OverviewCard
              label="模型服务"
              value={
                model.loading
                  ? '读取中'
                  : modelReady
                    ? '已就绪'
                    : '待配置'
              }
              detail={
                modelReady
                  ? model.data.modelId
                  : '配置兼容 OpenAI 协议的评审模型'
              }
              tone={modelReady ? 'success' : 'warning'}
              onClick={() => jumpSettings('model')}
            />
            <OverviewCard
              label="评审仓库"
              value={
                repositories.loading ? '读取中' : `${repoCount} 个仓库`
              }
              detail={
                repoCount > 0
                  ? '收到 PR / MR 事件后自动触发评审'
                  : '勾选或添加至少一个仓库以启用评审'
              }
              tone={repoCount > 0 ? 'success' : 'warning'}
              onClick={() => jumpSettings('platforms')}
            />
            <OverviewCard
              label="通知方式"
              value={
                notification.loading && webhookNotification.loading
                  ? '读取中'
                  : notifySummary
              }
              detail={notifyDetail}
              tone={notifyReady ? 'success' : 'muted'}
              onClick={() => jumpSettings('notification')}
            />
          </section>

          <Suspense fallback={<div className="load">正在加载评审记录…</div>}>
            <Reviews api={api} />
          </Suspense>
        </div>

        {nav === 'verifications' && (
          <Suspense fallback={<div className="load">正在加载复查记录…</div>}>
            <Verifications api={api} />
          </Suspense>
        )}

        {nav === 'users' && (
          <Suspense fallback={<div className="load">正在加载用户…</div>}>
            <Users api={api} />
          </Suspense>
        )}

        {nav === 'members' && (
          <Suspense fallback={<div className="load">正在加载成员…</div>}>
            <Members api={api} onDissolved={onLogout} />
          </Suspense>
        )}

        <div hidden={nav !== 'rules'}>
          <Rules
            api={api}
            readOnly={readOnly}
            active={nav === 'rules'}
            onDirtyChange={setRulesDirty}
          />
        </div>

        <div hidden={nav !== 'settings'}>
          <div className="settings-shell">
            <aside className="settings-nav" aria-label="配置分组">
              {settingsMenu.map((item) => (
                <button
                  key={item.key}
                  type="button"
                  className={
                    settingsTab === item.key
                      ? 'settings-nav-item active'
                      : 'settings-nav-item'
                  }
                  onClick={() => setSettingsTab(item.key)}
                >
                  <div className="settings-nav-top">
                    <span>{item.label}</span>
                    <i
                      className={'settings-dot ' + item.tone}
                      aria-hidden="true"
                    />
                  </div>
                  <small>{item.hint}</small>
                </button>
              ))}
            </aside>

            <div className="settings-content">
              <div
                className="settings-stack"
                hidden={settingsTab !== 'platforms'}
              >
                <Panel
                  title="代码平台与仓库"
                  badge={
                    <StatusPill tone={platformReady ? 'success' : 'warning'}>
                      {platformText} · {repoCount} 个仓库
                    </StatusPill>
                  }
                >
                  <Tabs
                    items={[
                      {
                        key: 'github',
                        label: ghReady ? 'GitHub · 已连接' : 'GitHub',
                        children: (
                          <Load state={github}>
                            {(data) => (
                              <PlatformForm
                                api={api}
                                platform="github"
                                readOnly={readOnly}
                                team={session.team}
                                initial={data}
                                onConfigChange={github.setData}
                                onRepositoriesChange={(list) =>
                                  Array.isArray(list)
                                    ? repositories.setData({ repositories: list })
                                    : repositories.refresh()
                                }
                              />
                            )}
                          </Load>
                        ),
                      },
                      {
                        key: 'gitlab',
                        label: glReady ? 'GitLab · 已连接' : 'GitLab',
                        children: (
                          <Load state={gitlab}>
                            {(data) => (
                              <PlatformForm
                                api={api}
                                platform="gitlab"
                                readOnly={readOnly}
                                team={session.team}
                                initial={data}
                                onConfigChange={gitlab.setData}
                                onRepositoriesChange={(list) =>
                                  Array.isArray(list)
                                    ? repositories.setData({ repositories: list })
                                    : repositories.refresh()
                                }
                              />
                            )}
                          </Load>
                        ),
                      },
                    ]}
                  />
                </Panel>
              </div>

              <div
                className="settings-narrow"
                hidden={settingsTab !== 'model'}
              >
                <Panel
                  title="模型配置"
                  badge={
                    <StatusPill tone={modelReady ? 'success' : 'warning'}>
                      {modelReady ? '已配置' : '待配置'}
                    </StatusPill>
                  }
                >
                  <Load state={model}>
                    {(data) => (
                      readOnly ? (
                        <p className="sub">
                          {data.configured ? `团队使用的模型：${data.modelId}` : '团队还没有配置模型，请联系团队管理员。'}
                        </p>
                      ) : (
                        <ModelForm
                          api={api}
                          initial={data}
                          onSaved={model.setData}
                        />
                      )
                    )}
                  </Load>
                </Panel>
              </div>

              <div
                className="settings-stack"
                hidden={settingsTab !== 'notification'}
              >
                <Panel
                  title="Webhook 通知（Grok Bot）"
                  badge={
                    <StatusPill tone={webhookReady ? 'success' : 'muted'}>
                      {webhookReady ? '已启用' : '未开启'}
                    </StatusPill>
                  }
                >
                  <Load state={webhookNotification}>
                    {(data) => (
                      readOnly ? (
                        <p className="sub">由团队管理员配置。</p>
                      ) : (
                        <WebhookNotificationForm
                          api={api}
                          initial={data}
                          onSaved={webhookNotification.setData}
                        />
                      )
                    )}
                  </Load>
                </Panel>

                <Panel
                  title="邮件通知"
                  badge={
                    <StatusPill tone={emailReady ? 'success' : 'muted'}>
                      {emailReady ? '已启用' : '未配置'}
                    </StatusPill>
                  }
                >
                  <Load state={notification}>
                    {(data) => (
                      readOnly ? (
                        <p className="sub">由团队管理员配置。</p>
                      ) : (
                        <NotificationForm
                          api={api}
                          initial={data}
                          onSaved={notification.setData}
                        />
                      )
                    )}
                  </Load>
                </Panel>
              </div>
            </div>
          </div>
        </div>
      </main>
    </>
  );
}

function App() {
  const [mode, setMode] = useState(readInitialTheme);
  const [session, setSession] = useState(undefined),
    [notice, setNotice] = useState(''),
    [error, setError] = useState(null),
    [attempt, setAttempt] = useState(0),
    [forbidden, setForbidden] = useState(0);

  useEffect(() => {
    document.documentElement.dataset.theme = mode;
    document
      .querySelector('meta[name="theme-color"]')
      ?.setAttribute('content', mode === 'dark' ? darkColors.page : lightColors.page);
    try {
      window.localStorage.setItem(THEME_STORAGE_KEY, mode);
    } catch {
      // ignore storage errors
    }
  }, [mode]);

  const toggleTheme = () =>
    setMode((prev) => (prev === 'dark' ? 'light' : 'dark'));

  const palette = mode === 'dark' ? darkColors : lightColors;
  const tokens = useMemo(() => createTokens(mode), [mode]);

  const api = useMemo(
    () =>
      createApi(
        fetch,
        () => {
          setSession(null);
          setNotice('会话已过期，请重新登录。');
        },
        undefined,
        () => setForbidden((count) => count + 1),
      ),
    [],
  );

  useEffect(() => {
    let current = true;
    api
      .get('/api/auth/session')
      .then((r) => current && setSession(r))
      .catch((e) => {
        if (current) {
          if (e.status === 401) setSession(null);
          else setError(e.message);
        }
      });
    return () => {
      current = false;
    };
  }, [api, attempt]);

  // 角色可能刚被管理员改过，被拒绝时重新读取身份，让界面跟上
  useEffect(() => {
    if (!forbidden) return;
    api
      .get('/api/auth/session')
      .then((next) => setSession((current) => current && next))
      .catch(() => {});
  }, [api, forbidden]);

  return (
    <ConfigProvider
      locale={zhCN}
      theme={{
        algorithm:
          mode === 'dark' ? theme.darkAlgorithm : theme.defaultAlgorithm,
        token: tokens,
        components: {
          Button: { primaryColor: palette.onAccent },
          Input: { colorBgContainer: palette.field },
          Table: {
            headerBg: palette.elevated,
            rowHoverBg: palette.elevated,
            borderColor: palette.borderSubtle,
          },
          Modal: {
            contentBg: palette.surface,
            headerBg: palette.surface,
          },
        },
      }}
    >
      {session === undefined ? (
        <div className="startup">
          <Brand />
          {error ? (
            <>
              <p role="alert">{error}</p>
              <Button
                onClick={() => {
                  setError(null);
                  setAttempt((a) => a + 1);
                }}
              >
                重试连接
              </Button>
            </>
          ) : (
            <p>正在连接工作区…</p>
          )}
        </div>
      ) : session?.mustChangePassword ? (
        <ForcedPassword
          api={api}
          session={session}
          mode={mode}
          onToggleTheme={toggleTheme}
          onSession={setSession}
          onLogout={() => {
            setSession(null);
            setNotice('');
          }}
        />
      ) : session ? (
        <Workspace
          key={session.admin ? 'admin' : 'member'}
          api={api}
          session={session}
          onSession={setSession}
          mode={mode}
          onToggleTheme={toggleTheme}
          onLogout={() => {
            setSession(null);
            setNotice('');
          }}
        />
      ) : (
        <Login
          api={api}
          notice={notice}
          mode={mode}
          onToggleTheme={toggleTheme}
          onLogin={(s) => {
            // 去掉地址里的邀请码
            if (window.location.hash) window.history.replaceState(null, '', window.location.pathname);
            setSession(s);
            setNotice('');
          }}
        />
      )}
    </ConfigProvider>
  );
}

createRoot(document.getElementById('root')).render(<App />);
