import React, { lazy, Suspense, useEffect, useMemo, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { Button, ConfigProvider, Input, Tabs, theme } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import { createApi } from './api.js';
import { tokens } from './theme.js';
import { Brand, Field, Load, Note, Panel, useLoad } from './common.jsx';
import { GithubForm, GitlabForm, ModelForm, NotificationForm, RepositoryForm } from './Settings.jsx';
import Rules from './Rules.jsx';
import './style.css';
const Reviews = lazy(() => import('./Reviews.jsx'));

function Login({ api, onLogin, notice }) {
  const [user, setUser] = useState(''),
    [pass, setPass] = useState(''),
    [busy, setBusy] = useState(false),
    [error, setError] = useState(null);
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
    <main className="login">
      <div className="login-intro">
        <Brand />
        <h1>
          把评审规则
          <br />
          落实到每次改动。
        </h1>
        <p className="intro-copy">
          配置模型与通知，追踪每一次 PR 评审。
          <br />
          只读代码，用证据给出意见。
        </p>
      </div>
      <section className="login-panel">
        <h2>登录管理台</h2>
        <p className="sub">使用部署时配置的管理员账号。</p>
        <form onSubmit={submit}>
          <Field id="username" label="用户名">
            <Input
              id="username"
              autoComplete="username"
              autoFocus
              required
              value={user}
              onChange={(e) => setUser(e.target.value)}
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
      </section>
    </main>
  );
}
function Workspace({ api, session, onLogout }) {
  const [rulesDirty, setRulesDirty] = useState(false);
  const github = useLoad(api, '/api/admin/github'),
    gitlab = useLoad(api, '/api/admin/gitlab'),
    model = useLoad(api, '/api/admin/model'),
    notification = useLoad(api, '/api/admin/notification'),
    repositories = useLoad(api, '/api/admin/repositories');
  const [busy, setBusy] = useState(false),
    [error, setError] = useState(null);
  const logout = async () => {
    if (rulesDirty && !window.confirm('评审规范有未保存草稿，退出将丢弃这些内容。确定退出？')) return;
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
  return (
    <>
      <header>
        <div className="header-inner">
          <Brand />
          <div className="account">
            <span>{session.username}</span>
            <Button onClick={logout} loading={busy}>
              退出
            </Button>
          </div>
        </div>
      </header>
      <main className="workspace">
        <Note value={error ? { kind: 'error', text: error } : null} />
        <div className="settings-grid">
          <div className="wide">
            <Panel n="01" title="仓库接入">
              <Tabs
                items={[
                  {
                    key: 'github',
                    label: 'GitHub',
                    children: (
                      <Load state={github}>
                        {(data) => <GithubForm api={api} initial={data} />}
                      </Load>
                    ),
                  },
                  {
                    key: 'gitlab',
                    label: 'GitLab',
                    children: (
                      <Load state={gitlab}>
                        {(data) => <GitlabForm api={api} initial={data} />}
                      </Load>
                    ),
                  },
                ]}
              />
            </Panel>
          </div>
          <Panel n="02" title="模型配置">
            <Load state={model}>
              {(data) => <ModelForm api={api} initial={data} />}
            </Load>
          </Panel>
          <Panel n="03" title="通知方式">
            <Load state={notification}>
              {(data) => <NotificationForm api={api} initial={data} />}
            </Load>
          </Panel>
          <div className="wide">
            <Panel n="04" title="评审仓库">
              <Load state={repositories}>
                {(data) => <RepositoryForm api={api} initial={data} />}
              </Load>
            </Panel>
          </div>
        </div>
        <Rules api={api} onDirtyChange={setRulesDirty} />
        <Suspense fallback={<div className="load">正在加载评审记录…</div>}>
          <Reviews api={api} />
        </Suspense>
      </main>
    </>
  );
}
function App() {
  const [session, setSession] = useState(undefined),
    [notice, setNotice] = useState(''),
    [error, setError] = useState(null),
    [attempt, setAttempt] = useState(0);
  const api = useMemo(
    () =>
      createApi(fetch, () => {
        setSession(null);
        setNotice('会话已过期，请重新登录。');
      }),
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
  return (
    <ConfigProvider
      locale={zhCN}
      theme={{
        algorithm: theme.darkAlgorithm,
        token: tokens,
        components: {
          Button: { primaryColor: tokens.colorTextLightSolid },
          Input: { colorBgContainer: '#20252a' },
          Table: { headerBg: '#20252a', rowHoverBg: '#2a3036' },
          Alert: {
            colorInfoBg: '#262b31',
            colorWarningBg: '#262b31',
            colorErrorBg: '#262b31',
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
      ) : session ? (
        <Workspace
          api={api}
          session={session}
          onLogout={() => {
            setSession(null);
            setNotice('');
          }}
        />
      ) : (
        <Login
          api={api}
          notice={notice}
          onLogin={(s) => {
            setSession(s);
            setNotice('');
          }}
        />
      )}
    </ConfigProvider>
  );
}
createRoot(document.getElementById('root')).render(<App />);
