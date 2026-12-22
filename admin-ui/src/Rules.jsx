import React, { useEffect, useState } from 'react';
import { Button, Input, Modal, Spin } from 'antd';
import { Note, Panel, StatusPill } from './common.jsx';
import {
  clearCleanConflicts,
  clearConflict,
  editRule,
  hasDrafts,
  isConflicted,
  loadRules,
  markConflict,
  mergeRules,
  reloadRule,
  removeRule,
  rulePayload,
  saveRule,
} from './rules.js';

function ruleTitle(id, content) {
  return content
    .match(/^#{1,6}[ \t]+(.+)$/m)?.[1]
    .trim()
    .replace(new RegExp('^' + id + '(?:\\s*[·:：-]\\s*|\\s+|$)', 'i'), '');
}

export default function Rules({ api, active = true, readOnly = false, onDirtyChange }) {
  const [rules, setRules] = useState(null);
  const [selected, setSelected] = useState('');
  const [newContent, setNewContent] = useState('');
  const [creating, setCreating] = useState(false);
  const [busy, setBusy] = useState('');
  const [note, setNote] = useState(null);
  const [conflicts, setConflicts] = useState({});
  const [modal, modalContext] = Modal.useModal();

  const dirty = hasDrafts(rules || {}) || !!newContent;
  const entry = rules?.[selected];
  const content = creating ? newContent : entry?.draft || '';
  const conflict =
    !creating && (entry?.remoteChanged || isConflicted(conflicts, selected));
  const maxLength = 16000;
  const maxRules = 20;
  const ruleEntries = Object.entries(rules || {});
  const ruleCount = ruleEntries.filter(([, rule]) => !rule.remoteDeleted).length;
  const atLimit = ruleCount >= maxRules;

  useEffect(() => {
    onDirtyChange(dirty);
  }, [dirty, onDirtyChange]);

  useEffect(() => {
    if (!dirty) return;
    const warn = (event) => {
      event.preventDefault();
      event.returnValue = '';
    };
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [dirty]);

  useEffect(() => {
    if (active && rules === null && !busy) {
      void load();
    }
  }, [active]);

  async function load() {
    setBusy('load');
    setNote(null);
    try {
      const result = await api.get('/api/admin/rules');
      const loaded = loadRules(result);
      setRules(loaded);
      setConflicts({});
      const firstId = Object.keys(loaded)[0] || '';
      if (!creating && firstId) setSelected((prev) => prev || firstId);
    } catch (e) {
      setNote({ kind: 'error', text: e.message });
    } finally {
      setBusy('');
    }
  }

  async function refreshList() {
    setBusy('refresh');
    setNote(null);
    try {
      const result = await api.get('/api/admin/rules');
      const nextRules = rules ? mergeRules(rules, result) : loadRules(result);
      setRules(nextRules);
      setConflicts((current) => clearCleanConflicts(current, nextRules));
      if (!creating && !nextRules[selected]) {
        setSelected(Object.keys(nextRules)[0] || '');
      }
      setNote({ kind: 'success', text: '已同步规则列表。' });
    } catch (e) {
      setNote({ kind: 'error', text: e.message });
    } finally {
      setBusy('');
    }
  }

  function failure(error, targetId = selected, isCreating = creating) {
    const stale = !isCreating && (error.status === 409 || error.status === 404);
    if (stale) setConflicts((current) => markConflict(current, targetId, false));
    setNote({
      kind: 'error',
      text: stale
        ? '规则已被其他操作修改或删除。草稿已保留，请重新读取后再编辑。'
        : error.message,
    });
  }

  async function save(event) {
    event.preventDefault();
    if (content.length > maxLength) {
      setNote({ kind: 'error', text: '每条规则最多 16000 个字符。', at: Date.now() });
      return;
    }
    if (!content.trim()) {
      setNote({ kind: 'error', text: '规则内容不能为空。', at: Date.now() });
      return;
    }
    setBusy('save');
    setNote(null);
    try {
      const result = creating
        ? await api.post('/api/admin/rules', { content: newContent })
        : await api.put(
            '/api/admin/rules/' + selected,
            rulePayload(rules, selected),
          );
      setRules((current) => saveRule(current, result));
      if (creating) {
        setNewContent('');
        setCreating(false);
        setSelected(result.id);
      } else {
        setConflicts((current) => clearConflict(current, selected));
      }
      setNote({ kind: 'success', text: '规则已保存，下一次评审生效。' });
    } catch (e) {
      failure(e);
    } finally {
      setBusy('');
    }
  }

  async function reloadSelected() {
    if (
      entry.draft !== entry.original &&
      !(await modal.confirm({
        title: '重新读取规则？',
        content: '这会丢弃当前规则的未保存草稿。其他规则的草稿会保留。',
        okText: '丢弃草稿并读取',
        cancelText: '保留草稿',
      }))
    )
      return;
    setBusy('reload');
    setNote(null);
    try {
      const result = await api.get('/api/admin/rules');
      const fresh = result.find((rule) => rule.id === selected);
      if (fresh) setRules((current) => reloadRule(current, fresh));
      else {
        const remaining = removeRule(rules, selected);
        setRules(remaining);
        setSelected(Object.keys(remaining)[0] || '');
      }
      setConflicts((current) => clearConflict(current, selected));
      setNote({
        kind: 'success',
        text: fresh
          ? '已读取服务器上的最新内容。'
          : '该规则已被删除，其他草稿已保留。',
      });
    } catch (e) {
      failure(e);
    } finally {
      setBusy('');
    }
  }

  async function deleteRule(id, rule) {
    if (
      !(await modal.confirm({
        title: '删除 ' + id + '？',
        content:
          '删除后，后续评审将不再使用此规则。这条规则的未保存内容也会丢弃。',
        okText: '确认删除',
        cancelText: '取消',
        okButtonProps: { danger: true },
      }))
    )
      return;
    setBusy('delete');
    setNote(null);
    try {
      await api.delete('/api/admin/rules/' + id, {
        previousContent: rule.rawOriginal ?? rule.original,
      });
      const remaining = removeRule(rules, id);
      setRules(remaining);
      setConflicts((current) => clearConflict(current, id));
      if (id === selected) setSelected(Object.keys(remaining)[0] || '');
      setNote({ kind: 'success', text: '规则已删除，下一次评审生效。' });
    } catch (e) {
      if (e.status === 409 || e.status === 404) {
        setSelected(id);
        setCreating(false);
        failure(e, id, false);
      } else {
        setNote({ kind: 'error', text: e.message });
      }
    } finally {
      setBusy('');
    }
  }

  return (
    <Panel
      title="评审规则"
      subtitle="用 Markdown 维护全局判定标准与示例（保存后下次评审生效）；各仓库还可在目标分支 .pr-review/rules/*.md 添加专属规则。"
      badge={
        dirty ? (
          <StatusPill tone="warning">有未保存草稿</StatusPill>
        ) : (
          rules !== null && (
            <StatusPill tone="muted">
              {ruleCount} / {maxRules} 条
            </StatusPill>
          )
        )
      }
      extra={
        <>
          {!readOnly && (
            <Button
              type="primary"
              disabled={!!busy || atLimit || rules === null}
              onClick={() => {
                setCreating(true);
                setSelected('');
                setNote(null);
              }}
            >
              新增规则
            </Button>
          )}
          <Button
            disabled={!!busy}
            loading={busy === 'refresh'}
            onClick={refreshList}
          >
            刷新列表
          </Button>
        </>
      }
      className="rules-panel"
    >
      {modalContext}
      {busy === 'load' && (
        <div className="load">
          <Spin size="small" />
          正在读取规则…
        </div>
      )}
      {rules === null && !busy && (
        <div className="rules-load-error">
          <Note value={note} />
          <Button onClick={load}>重试读取规则</Button>
        </div>
      )}
      {rules !== null && (
        <div className="rules-workbench">
          <aside className="rules-sidebar" aria-label="已保存规则">
            {ruleEntries.length > 0 ? (
              <ul className="rules-list" tabIndex={0}>
                {ruleEntries.map(([id, rule]) => {
                  const title = ruleTitle(id, rule.original);
                  const isSelected = !creating && selected === id;
                  const isDirty = rule.draft !== rule.original;
                  return (
                    <li
                      key={id}
                      className={isSelected ? 'rule-item active' : 'rule-item'}
                    >
                      <button
                        type="button"
                        className="rule-select-btn"
                        aria-current={isSelected ? 'true' : undefined}
                        onClick={() => {
                          setSelected(id);
                          setCreating(false);
                          setNote(
                            rule.remoteChanged ||
                              isConflicted(conflicts, id, false)
                              ? {
                                  kind: 'error',
                                  text: '规则已被其他操作修改或删除。草稿已保留，请重新读取后再编辑。',
                                }
                              : null,
                          );
                        }}
                      >
                        <div className="rule-item-top">
                          <span className="rule-id-chip mono">{id}</span>
                          <span className="rule-item-title">
                            {title || '未命名规则'}
                          </span>
                          {isDirty && (
                            <span className="rules-unsaved">未保存</span>
                          )}
                          {rule.remoteChanged && (
                            <span className="rules-unsaved">
                              {rule.remoteDeleted ? '远端已删' : '远端已改'}
                            </span>
                          )}
                        </div>
                        {typeof rule.triggered === 'number' && (
                          <div className="rule-stats">
                            触发 {rule.triggered} · 丢弃 {rule.discarded || 0}
                          </div>
                        )}
                      </button>
                    </li>
                  );
                })}
              </ul>
            ) : (
              <p className="rules-empty">
                {readOnly
                  ? '团队还没有全局规则。'
                  : '暂无全局规则。点击右上角「新增规则」创建，或在仓库目标分支配置专属规则。'}
              </p>
            )}
            {atLimit && (
              <small className="rules-limit-hint">
                已达 {maxRules} 条上限，删除一条后可新增。
              </small>
            )}
          </aside>

          <div className="rules-editor-pane">
            {creating || entry ? (
              <form key={creating ? 'new' : selected} onSubmit={save}>
                <div className="rules-editor-head">
                  <div>
                    <h3>
                      {creating
                        ? '新建全局规则'
                        : selected +
                          (ruleTitle(selected, entry.original)
                            ? ' · ' + ruleTitle(selected, entry.original)
                            : '')}
                    </h3>
                    <small>
                      {selected === 'R2' &&
                        !creating &&
                        'R2 专用于凭据泄露，启用时也会按文件名报告疑似密钥文件。'}
                      {readOnly ? '规则由团队管理员维护。' : '切换其他规则会自动保留当前草稿。'}
                    </small>
                  </div>
                  {!readOnly && !creating && entry && (
                    <Button
                      danger
                      size="small"
                      aria-label={'删除 ' + selected}
                      disabled={!!busy || entry.remoteChanged}
                      onClick={() => deleteRule(selected, entry)}
                    >
                      删除规则
                    </Button>
                  )}
                </div>
                <div className="field">
                  <label htmlFor="rule-markdown">Markdown 内容</label>
                  <Input.TextArea
                    id="rule-markdown"
                    aria-describedby="rule-markdown-hint"
                    value={content}
                    rows={16}
                    maxLength={maxLength}
                    disabled={!!busy}
                    readOnly={readOnly}
                    spellCheck={false}
                    placeholder={
                      creating
                        ? '# 规则标题\n\n判为问题：...\n\n不判为问题：...\n'
                        : undefined
                    }
                    onChange={(e) => {
                      creating
                        ? setNewContent(e.target.value)
                        : setRules((current) =>
                            editRule(current, selected, e.target.value),
                          );
                      if (!conflict) setNote(null);
                    }}
                  />
                  <small id="rule-markdown-hint">
                    可写标题、问题判定、排除条件和示例 · {content.length} /{' '}
                    {maxLength} 字符
                  </small>
                </div>
                <div className="actions" hidden={readOnly}>
                  <Button
                    type="primary"
                    htmlType="submit"
                    loading={busy === 'save'}
                    disabled={
                      !!busy ||
                      !content.trim() ||
                      content.length > maxLength ||
                      (creating && atLimit) ||
                      (!creating && entry.draft === entry.original) ||
                      conflict
                    }
                  >
                    保存规则
                  </Button>
                  {!creating && conflict && (
                    <Button
                      disabled={!!busy}
                      loading={busy === 'reload'}
                      onClick={reloadSelected}
                    >
                      重新读取
                    </Button>
                  )}
                  {creating && (
                    <Button
                      disabled={!!busy}
                      onClick={() => {
                        if (!newContent) {
                          setCreating(false);
                          setSelected(Object.keys(rules || {})[0] || '');
                        } else
                          modal.confirm({
                            title: '丢弃新规则草稿？',
                            content: '草稿尚未保存。',
                            okText: '丢弃草稿',
                            cancelText: '继续编辑',
                            onOk: () => {
                              setNewContent('');
                              setCreating(false);
                              setSelected(Object.keys(rules || {})[0] || '');
                              setNote(null);
                            },
                          });
                      }}
                    >
                      取消新增
                    </Button>
                  )}
                </div>
                <Note value={note} />
              </form>
            ) : (
              <div className="rules-placeholder">
                <p className="sub">{readOnly ? '在左侧选择一条规则查看。' : '在左侧选择一条规则进行编辑，或点击「新增规则」。'}</p>
                <Note value={note} />
              </div>
            )}
          </div>
        </div>
      )}
    </Panel>
  );
}
