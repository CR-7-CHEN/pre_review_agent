import React, { useEffect, useState } from 'react';
import { Button, Modal, Table, Tag, Typography } from 'antd';
import { Load, Note, Panel, StatusPill, useLoad } from './common.jsx';
import { PasswordField } from './Account.jsx';
import { canCopyInvite, formatDateTime, inviteLink, inviteStatusMeta, invitesPath } from './account.js';

const PATH = '/api/admin/team';
const INVITE_PAGE_SIZE = 10;
const formatTime = formatDateTime;

function DissolveForm({ api, onDissolved }) {
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);
  const showError = (text) => setError(text ? { kind: 'error', text, at: Date.now() } : null);
  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    if (!password) {
      showError('请填写当前登录密码。');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await api.delete(PATH, { currentPassword: password });
      onDissolved();
    } catch (failure) {
      showError(failure.message);
      setBusy(false);
    }
  }
  return (
    <form onSubmit={submit} noValidate>
      <p className="account-warning">
        全部成员账号、配置、规则和评审记录都会删除，不能恢复。请先到「代码平台与仓库」关闭评审仓库，否则代码平台上的
        Webhook 会留下来，需要手动删除。
      </p>
      <PasswordField
        id="dissolve-password"
        label="当前账号密码"
        placeholder="请输入当前登录密码"
        autoComplete="current-password"
        autoFocus
        value={password}
        onChange={setPassword}
      />
      <Button danger type="primary" htmlType="submit" block loading={busy}>
        永久解散团队
      </Button>
      <Note value={error} />
    </form>
  );
}

export default function Members({ api, onDissolved, onOpenAccount }) {
  const state = useLoad(api, PATH);
  const [invitePage, setInvitePage] = useState(1);
  const inviteState = useLoad(api, invitesPath({ page: invitePage, size: INVITE_PAGE_SIZE }));
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState(null);
  const [dissolving, setDissolving] = useState(false);
  const [modal, modalContext] = Modal.useModal();

  useEffect(() => {
    const data = inviteState.data;
    if (data?.page === invitePage && !data.items.length && invitePage > 1) {
      setInvitePage(Math.max(1, Math.ceil(data.total / INVITE_PAGE_SIZE)));
    }
  }, [inviteState.data, invitePage]);

  function refreshAll() {
    state.refresh();
    inviteState.refresh();
  }

  async function run(action, successText, resetInvitePage = false) {
    setBusy(true);
    setNote(null);
    try {
      const result = await action();
      if (successText) setNote({ kind: 'success', text: successText, at: Date.now() });
      state.refresh();
      if (resetInvitePage && invitePage !== 1) setInvitePage(1);
      else inviteState.refresh();
      return result;
    } catch (error) {
      setNote({ kind: 'error', text: error.message, at: Date.now() });
      refreshAll();
      return null;
    } finally {
      setBusy(false);
    }
  }

  const confirm = (title, content, okText, danger = true) =>
    modal.confirm({ title, content, okText, cancelText: '取消', okButtonProps: { danger } });

  async function invite() {
    const result = await run(() => api.post(PATH + '/invites', {}), null, true);
    if (!result) return;
    modal.success({
      title: '邀请码已生成',
      width: 520,
      content: (
        <>
          <p className="account-tip">
            {formatTime(result.expiresAt)} 前有效，有效期内可反复邀请多人加入团队；也可在下方「邀请记录」中随时复制。
          </p>
          <div className="invite-copy">
            <span>邀请码</span>
            <Typography.Text copyable className="mono temporary-password">
              {result.code}
            </Typography.Text>
            <span>注册链接</span>
            <Typography.Text copyable className="mono">
              {inviteLink(window.location.origin, import.meta.env.BASE_URL, result.code)}
            </Typography.Text>
          </div>
        </>
      ),
      okText: '已复制，关闭',
    });
  }

  async function changeRole(row) {
    const promote = row.role !== 'ADMIN';
    if (
      !(await confirm(
        promote ? `把「${row.username}」设为管理员？` : `把「${row.username}」改为员工？`,
        promote
          ? '对方可以修改令牌、模型、通知和规则，也可以管理成员。'
          : '对方只能查看记录和开关评审仓库，其生成的有效邀请码会作废。',
        promote ? '设为管理员' : '改为员工',
        !promote,
      ))
    )
      return;
    await run(
      () => api.put(`${PATH}/members/${row.id}/role`, { role: promote ? 'ADMIN' : 'MEMBER' }),
      `「${row.username}」已${promote ? '设为管理员' : '改为员工'}。`,
    );
  }

  async function remove(row) {
    if (
      !(await confirm(`移除「${row.username}」？`, '对方会立即退出，账号随之删除。手机号和用户名可以重新注册。', '移除成员'))
    )
      return;
    await run(() => api.delete(`${PATH}/members/${row.id}`, {}), `已移除「${row.username}」。`);
  }

  async function reset(row) {
    if (
      !(await confirm(`重置「${row.username}」的密码？`, '原密码立即失效，对方需要用临时密码登录并修改密码。', '重置密码'))
    )
      return;
    const result = await run(() => api.post(`${PATH}/members/${row.id}/reset-password`, {}));
    if (!result) return;
    modal.success({
      title: '临时密码已生成',
      content: (
        <>
          <p className="account-tip">只显示这一次，请现在复制并转交给「{row.username}」。</p>
          <Typography.Text copyable className="mono temporary-password">
            {result.temporaryPassword}
          </Typography.Text>
        </>
      ),
      okText: '已复制，关闭',
    });
  }

  async function copyInvite(row) {
    setBusy(true);
    setNote(null);
    try {
      const result = await api.post(`${PATH}/invites/${row.id}/copy`, {});
      if (!result?.code) throw new Error('未获取到邀请码');
      await navigator.clipboard.writeText(result.code);
      setNote({ kind: 'success', text: '邀请码已复制。', at: Date.now() });
    } catch (error) {
      setNote({
        kind: 'error',
        text: error.status ? error.message : '复制失败，请允许管理台访问剪贴板后重试。',
        at: Date.now(),
      });
      if (error.status) inviteState.refresh();
    } finally {
      setBusy(false);
    }
  }

  async function revoke(row) {
    if (!(await confirm('撤销这个邀请码？', '撤销后不能再用它加入团队。', '撤销'))) return;
    await run(() => api.delete(`${PATH}/invites/${row.id}`, {}), '邀请码已撤销。');
  }

  const memberColumns = [
    {
      title: '用户名',
      dataIndex: 'username',
      ellipsis: true,
      render: (name, row) => (
        <>
          {name} {row.self && <Tag>我</Tag>}
        </>
      ),
    },
    { title: '手机号', dataIndex: 'phone', width: 130, render: (phone) => phone || '—' },
    { title: '角色', dataIndex: 'role', width: 90, render: (role) => (role === 'ADMIN' ? '管理员' : '员工') },
    { title: '加入时间', dataIndex: 'joinedAt', width: 180, render: (time) => (time ? formatTime(time) : '—') },
    {
      title: '状态',
      dataIndex: 'active',
      width: 110,
      render: (active) => <StatusPill tone={active ? 'success' : 'warning'}>{active ? '正常' : '已停用'}</StatusPill>,
    },
    {
      title: '操作',
      width: 270,
      render: (_, row) => {
        if (row.self)
          return (
            <Button size="small" onClick={onOpenAccount}>
              账号设置
            </Button>
          );
        return (
          <div className="row-actions">
            <Button size="small" disabled={busy} onClick={() => changeRole(row)}>
              {row.role === 'ADMIN' ? '改为员工' : '设为管理员'}
            </Button>
            {row.role === 'MEMBER' && (
              <Button size="small" disabled={busy} onClick={() => reset(row)}>
                重置密码
              </Button>
            )}
            <Button size="small" danger disabled={busy} onClick={() => remove(row)}>
              移除
            </Button>
          </div>
        );
      },
    },
  ];

  const inviteColumns = [
    { title: '生成人', dataIndex: 'createdBy', width: '10%', ellipsis: true },
    {
      title: '状态',
      dataIndex: 'status',
      width: '9%',
      render: (value) => {
        const meta = inviteStatusMeta(value);
        return <StatusPill tone={meta.tone}>{meta.text}</StatusPill>;
      },
    },
    { title: '已邀请', dataIndex: 'usedCount', width: '8%', render: (count) => `${count || 0} 人` },
    { title: '最近使用人', dataIndex: 'lastUsedBy', width: '11%', ellipsis: true, render: (name) => name || '—' },
    { title: '生成时间', dataIndex: 'createdAt', width: '15%', render: formatTime },
    { title: '最近使用时间', dataIndex: 'lastUsedAt', width: '15%', render: (time) => (time ? formatTime(time) : '—') },
    { title: '有效期至', dataIndex: 'expiresAt', width: '15%', render: formatTime },
    {
      title: '操作',
      width: 180,
      fixed: 'right',
      render: (_, row) => {
        const copyable = canCopyInvite(row);
        const disabledReason =
          row.status === 'EXPIRED'
            ? '邀请码已过期，不能复制'
            : row.status === 'REVOKED'
              ? '邀请码已撤销，不能复制'
              : !row.copyable
                ? '旧邀请码未保存可复制内容，请重新生成'
                : undefined;
        return (
          <div className="row-actions">
            <Button
              size="small"
              disabled={busy || !copyable}
              title={disabledReason}
              onClick={() => copyInvite(row)}
            >
              复制邀请码
            </Button>
            {row.status === 'ACTIVE' && (
              <Button size="small" danger disabled={busy} onClick={() => revoke(row)}>
                撤销
              </Button>
            )}
          </div>
        );
      },
    },
  ];

  return (
    <>
      {modalContext}
      <Load state={state}>
        {(data) => {
          const members = data.members;
          return (
            <div className="settings-stack">
              <Panel
                title={data.teamName + ' · 成员管理'}
                badge={<StatusPill tone="muted">{members.length} 人</StatusPill>}
                extra={
                  <>
                    {data.canDissolve && (
                      <Button danger disabled={busy} onClick={() => setDissolving(true)}>
                        解散团队
                      </Button>
                    )}
                    <Button type="primary" disabled={busy} onClick={invite}>
                      邀请成员
                    </Button>
                    <Button onClick={refreshAll} loading={!!(state.refreshing || inviteState.refreshing)}>
                      刷新
                    </Button>
                  </>
                }
              >
                <Note value={note} />
                <Table
                  rowKey="id"
                  dataSource={members}
                  columns={memberColumns}
                  tableLayout="fixed"
                  scroll={{ x: 940 }}
                  size="middle"
                  pagination={members.length > 20 ? { pageSize: 20, showSizeChanger: false } : false}
                />
              </Panel>
              <Panel
                title="邀请记录"
                badge={inviteState.data ? <StatusPill tone="muted">{inviteState.data.total} 条</StatusPill> : null}
                subtitle="邀请码在有效期内可反复邀请多人加入，随时可复制；过期或撤销后不可再用和复制。"
              >
                <Load state={inviteState}>
                  {(result) => (
                    <Table
                      rowKey="id"
                      dataSource={result.items}
                      loading={!!inviteState.refreshing}
                      columns={inviteColumns}
                      tableLayout="fixed"
                      scroll={{ x: 1160 }}
                      size="middle"
                      pagination={{
                        current: result.page,
                        pageSize: INVITE_PAGE_SIZE,
                        total: result.total,
                        showTotal: (total) => '共 ' + total + ' 条',
                        showSizeChanger: false,
                        hideOnSinglePage: false,
                        onChange: setInvitePage,
                      }}
                      locale={{ emptyText: '还没有邀请记录。' }}
                    />
                  )}
                </Load>
              </Panel>
            </div>
          );
        }}
      </Load>
      <Modal
        open={dissolving}
        title="解散团队"
        footer={null}
        onCancel={() => setDissolving(false)}
        destroyOnHidden
        width={420}
      >
        <DissolveForm api={api} onDissolved={onDissolved} />
      </Modal>
    </>
  );
}
