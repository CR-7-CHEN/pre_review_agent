import React, { useCallback, useEffect, useState } from 'react';
import { Button, Spin } from 'antd';

export function useLoad(api, path) {
  const [version, setVersion] = useState(0);
  const [state, setState] = useState({ loading: true });
  const refresh = useCallback(() => setVersion((v) => v + 1), []);
  useEffect(() => {
    let current = true;
    setState({ loading: true });
    api
      .get(path)
      .then((data) => current && setState({ data }))
      .catch((e) => current && setState({ error: e.message }));
    return () => {
      current = false;
    };
  }, [api, path, version]);
  return { ...state, refresh };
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
  return value ? (
    <div
      role={value.kind === 'error' ? 'alert' : 'status'}
      className={'feedback ' + value.kind}
    >
      {value.text}
    </div>
  ) : null;
}
export function Panel({ n, title, subtitle, extra, children }) {
  return (
    <section className="panel" aria-labelledby={'panel-' + n}>
      <div className="panelhead">
        <div>
          <span className="section-index">{n}</span>
          <h2 id={'panel-' + n}>{title}</h2>
        </div>
        {extra}
      </div>
      {subtitle && <p className="sub">{subtitle}</p>}
      {children}
    </section>
  );
}
export function Field({ id, label, hint, hintSuccess, children }) {
  return (
    <div className="field">
      <label htmlFor={id}>{label}</label>
      {children}
      {hint && (
        <small id={id + '-hint'} className={hintSuccess ? 'hint-success' : undefined}>
          {hint}
        </small>
      )}
    </div>
  );
}
export function Brand() {
  return (
    <span className="brand">
      <svg viewBox="0 0 32 32" aria-hidden="true">
        <g
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <path d="M9 10v12m14-12v2a6 6 0 01-6 6h-2a6 6 0 00-6 5" />
          <circle cx="9" cy="7" r="3" />
          <circle cx="23" cy="7" r="3" />
          <circle cx="9" cy="25" r="3" />
        </g>
      </svg>
      <b>PR 评审助手</b>
    </span>
  );
}
