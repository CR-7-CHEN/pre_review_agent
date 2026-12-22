import React, { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import { Button, Spin, message } from 'antd';

const ToastContext = createContext(null);

export function ToastProvider({ children }) {
  const [api, contextHolder] = message.useMessage({ duration: 3, maxCount: 3 });
  return (
    <ToastContext.Provider value={api}>
      {contextHolder}
      {children}
    </ToastContext.Provider>
  );
}

export function useLoad(api, path) {
  const [version, setVersion] = useState(0);
  const [state, setState] = useState({ loading: true });
  const refresh = useCallback(() => setVersion((v) => v + 1), []);
  const setData = useCallback((data) => setState({ data }), []);
  useEffect(() => {
    let current = true;
    setState((prev) => (prev.data ? { ...prev, refreshing: true } : { loading: true }));
    api
      .get(path)
      .then((data) => current && setState({ data }))
      .catch((e) => current && setState({ error: e.message }));
    return () => {
      current = false;
    };
  }, [api, path, version]);
  return { ...state, refresh, setData };
}

export function Load({ state, children }) {
  if (state.loading)
    return (
      <div className="load">
        <Spin size="small" /> 正在读取…
      </div>
    );
  if (state.error)
    return (
      <div role="alert" className="feedback error">
        {state.error}{' '}
        <Button size="small" onClick={state.refresh}>
          重试
        </Button>
      </div>
    );
  return children(state.data);
}

export function Note({ value }) {
  const toast = useContext(ToastContext);
  const lastRef = useRef(null);
  useEffect(() => {
    if (!value) {
      lastRef.current = null;
      return;
    }
    const sig = `${value.kind}:${value.text}:${value.at ?? ''}`;
    if (lastRef.current === sig) return;
    lastRef.current = sig;
    const type = value.kind === 'error' ? 'error' : value.kind === 'warning' ? 'warning' : 'success';
    toast?.open({ type, content: value.text, duration: 3 });
  }, [value, toast]);
  return null;
}

export function StatusPill({ tone = 'muted', children }) {
  return (
    <span className={'status-pill ' + tone}>
      <i aria-hidden="true" />
      {children}
    </span>
  );
}

export function Panel({ n, title, subtitle, badge, extra, className = '', children }) {
  const headingId = 'panel-' + (n || title);
  return (
    <section
      className={className ? 'panel ' + className : 'panel'}
      aria-labelledby={headingId}
    >
      <div className="panelhead">
        <div className="panelhead-title">
          {n && <span className="section-index">{n}</span>}
          <h2 id={headingId}>{title}</h2>
          {badge}
        </div>
        {extra && <div className="panelhead-extra">{extra}</div>}
      </div>
      {subtitle && <p className="sub">{subtitle}</p>}
      {children}
    </section>
  );
}

export function Field({ id, label, hint, hintSuccess, hintError, children }) {
  return (
    <div className="field">
      <label htmlFor={id}>{label}</label>
      {children}
      {hint && (
        <small
          id={id + '-hint'}
          className={hintError ? 'hint-error' : hintSuccess ? 'hint-success' : undefined}
        >
          {hint}
        </small>
      )}
    </div>
  );
}

export function Brand() {
  return (
    <span className="brand">
      <span className="brand-mark" aria-hidden="true">
        <svg viewBox="0 0 32 32">
          <g
            fill="none"
            stroke="currentColor"
            strokeWidth="2.2"
            strokeLinecap="round"
            strokeLinejoin="round"
          >
            <path d="M9 10v12m14-12v2a6 6 0 01-6 6h-2a6 6 0 00-6 5" />
            <circle cx="9" cy="7" r="3" />
            <circle cx="23" cy="7" r="3" />
            <circle cx="9" cy="25" r="3" />
          </g>
        </svg>
      </span>
      <b>PR 评审助手</b>
    </span>
  );
}
