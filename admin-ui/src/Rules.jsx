import React, { useEffect, useState } from 'react';
import { Button, Input, Modal, Spin } from 'antd';
import { Note } from './common.jsx';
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

export default function Rules({ api, onDirtyChange }) {
  const [open, setOpen] = useState(false);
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
  const conflict = !creating && (entry?.remoteChanged || isConflicted(conflicts, selected));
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

  async function load() {
    setBusy('load');
    setNote(null);
    try {
      const result = await api.get('/api/admin/rules');
      setRules(loadRules(result));
      setConflicts({});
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
      setNote({ kind: 'success', text: '已同步规则列表。' });
    } catch (e) {
      setNote({ kind: 'error', text: e.message });
    } finally {
      setBusy('');
    }
  }

  function toggle() {
    setOpen(!open);
    if (!open && rules === null && !busy) void load();
  }

  function closeEdit() {
    if (busy) return;
    setSelected('');
    setNote(null);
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
      setNote({ kind: 'error', text: '每条规则最多 16000 个字符。' });
      return;
    }
    if (!content.trim()) {
      setNote({ kind: 'error', text: '规则内容不能为空。' });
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
      if (creating) setNewContent('');
      else setConflicts((current) => clearConflict(current, selected));
      setSelected('');
      setCreating(false);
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
        setSelected('');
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
      setRules((current) => removeRule(current, id));
      setConflicts((current) => clearConflict(current, id));
      if (id === selected) setSelected('');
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

  const editor = (creating || entry) && (
    <form key={creating ? 'new' : selected} onSubmit={save}>
      <div className="field">
        <label htmlFor="rule-markdown">
          {creating ? '新规则' : selected} · Markdown 内容
        </label>
        <Input.TextArea
          id="rule-markdown"
          aria-describedby="rule-markdown-hint"
          value={content}
          rows={16}
          maxLength={maxLength}
          disabled={!!busy}
          autoFocus
          spellCheck={false}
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
          {selected === 'R2' && !creating && 'R2 专用于凭据泄露。启用时系统也会按文件名报告疑似密钥文件。'}
          可写标题、问题判定、排除条件和示例。
          {creating ? '切换规则会保留草稿。' : '关闭弹窗会保留草稿。'}
          {content.length} / {maxLength} 字符。
        </small>
      </div>
      <div className="actions">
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
        {creating ? (
          <Button
            disabled={!!busy}
            onClick={() => {
              if (!newContent) setCreating(false);
              else
                modal.confirm({
                  title: '丢弃新规则草稿？',
                  content: '草稿尚未保存。',
                  okText: '丢弃草稿',
                  cancelText: '继续编辑',
                  onOk: () => {
                    setNewContent('');
                    setCreating(false);
                    setNote(null);
                  },
                });
            }}
          >
            取消新增
          </Button>
        ) : (
          <Button disabled={!!busy} onClick={closeEdit}>
            关闭编辑
          </Button>
        )}
      </div>
    </form>
  );

  return (
    <section className="panel rules-panel" aria-label="评审规范">
      {modalContext}
      <div className="panelhead">
        <div>
          <h2>评审规范</h2>
          {dirty && <span className="rules-unsaved">有未保存草稿</span>}
        </div>
        <Button
          aria-expanded={open}
          aria-controls="rules-editor"
          onClick={toggle}
        >
          {open ? '收起规则' : '管理规则'}
        </Button>
      </div>
      <p className="sub">
        用 Markdown 维护判定标准和示例，保存后从下一次评审开始使用。
      </p>
      <div id="rules-editor" hidden={!open}>
        {busy === 'load' && (
          <div className="load">
            <Spin size="small" />
            正在读取规则…
          </div>
        )}
        {rules === null && !busy && (
          <Button onClick={load}>重试读取规则</Button>
        )}
        {rules !== null && (
          <>
            <div className="rules-toolbar">
              <Button
                disabled={!!busy || atLimit}
                onClick={() => {
                  setCreating(true);
                  setSelected('');
                  setNote(null);
                }}
              >
                新增规则
              </Button>
              <Button
                disabled={!!busy}
                loading={busy === 'refresh'}
                onClick={refreshList}
              >
                刷新列表
              </Button>
              <small role="status">已保存 {ruleCount} / {maxRules} 条</small>
              {atLimit && <small>删除一条后可新增。</small>}
            </div>
            {ruleEntries.length > 0 ? (
              <ul className="rules-list" aria-label="已保存规则" tabIndex={0}>
                {ruleEntries.map(([id, rule]) => {
                  const title = rule.original.match(/^#{1,6}[ \t]+(.+)$/m)?.[1]
                    .trim()
                    .replace(new RegExp('^' + id + '(?:\\s*[·:：-]\\s*|\\s+|$)', 'i'), '');
                  return (
                    <li key={id}>
                      <div className="rule-name">
                        <span>{title ? id + ' · ' + title : id}</span>
                        {typeof rule.triggered === 'number' && (
                          <small className="rule-stats">
                            触发 {rule.triggered} · 丢弃 {rule.discarded || 0}
                          </small>
                        )}
                        {rule.draft !== rule.original && (
                          <span className="rules-unsaved">未保存</span>
                        )}
                        {rule.remoteChanged && (
                          <span className="rules-unsaved">{rule.remoteDeleted ? '远端已删除' : '远端已修改'}</span>
                        )}
                      </div>
                      <div className="rule-actions">
                        <Button
                          aria-label={'编辑 ' + id}
                          disabled={!!busy}
                          onClick={() => {
                            setSelected(id);
                            setCreating(false);
                            setNote(
                              rule.remoteChanged || isConflicted(conflicts, id, false)
                                ? {
                                    kind: 'error',
                                    text: '规则已被其他操作修改或删除。草稿已保留，请重新读取后再编辑。',
                                  }
                                : null,
                            );
                          }}
                        >
                          编辑
                        </Button>
                        <Button
                          danger
                          aria-label={'删除 ' + id}
                          disabled={!!busy || rule.remoteChanged}
                          onClick={() => deleteRule(id, rule)}
                        >
                          删除
                        </Button>
                      </div>
                    </li>
                  );
                })}
              </ul>
            ) : !creating && (
              <p className="rules-empty">
                暂无评审规范。删除全部全局规则且仓库未配置专属规则时，新触发的 PR/MR 会标记为「未配置评审规则」并在评论与通知中说明；新增规则后恢复正常评审。
              </p>
            )}
            {creating && editor}
          </>
        )}
        {!entry && <Note value={note} />}
      </div>
      <Modal
        className="rule-edit-modal"
        title={'编辑规则 ' + selected}
        open={!!entry}
        width={720}
        footer={null}
        onCancel={closeEdit}
        destroyOnHidden
        centered
      >
        {entry && editor}
        {entry && <Note value={note} />}
      </Modal>
    </section>
  );
}
