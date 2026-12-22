import React, { useState } from 'react';
import { Button, Modal, Table, Tag, Typography } from 'antd';
import { Load, Note, Panel, StatusPill, useLoad } from './common.jsx';
import { PasswordField } from './Account.jsx';
import { inviteLink } from './account.js';

const PATH = '/api/admin/team';
const formatTime = (time) => new Date(time).toLocaleString('zh-CN', { hour12: false });

function DissolveForm({ api, onDissolved }) {
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);
  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    if (!password) {
      setError('请填写当前密码。');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await api.delete(PATH, { currentPassword: password });
      onDissolved();
    } catch (failure) {
      setError(failure.message);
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
        label="当前密码"
        autoComplete="current-password"
        autoFocus
        value={password}
        onChange={setPassword}
      />
      <Button danger type="primary" htmlType="submit" block loading={busy}>
        永久解散团队
      </Button>
      <Note value={error ? { kind: 'error', text: error } : null} />
    </form>
  );
}

export default function Members({ api, onDissolved }) {
  const state = useLoad(api, PATH);
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState(null);
  const [dissolving, setDissolving] = useState(false);
  const [modal, modalContext] = Modal.useModal();

  async function run(action, successText) {
    setBusy(true);
    setNote(null);
    try {
      const result = await action();
      if (successText) setNote({ kind: 'success', text: successText });
      state.refresh();
      return result;
    } catch (error) {
      setNote({ kind: 'error', text: error.message });
      state.refresh();
      return null;
    } finally {
      setBusy(false);
    }
  }

  const confirm = (title, content, okText, danger = true) =>
    modal.confirm({ title, content, okText, cancelText: '取消', okButtonProps: { danger } });

  async function invite() {
    const result = await run(() => api.post(PATH + '/invites', {}));
    if (!result) return;
    modal.success({
      title: '邀请码已生成',
      width: 520,
      content: (
        <>
          <p className="account-tip">
            只显示这一次，{formatTime(result.expiresAt)} 前有效，只能用一次。请把邀请码或链接发给对方。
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
          : '对方只能查看记录和开关评审仓库，其生成的未使用邀请码会作废。',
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
        if (row.deployer) return <span className="sub">由部署者管理</span>;
        if (row.self) return <span className="sub">点击右上角用户名管理</span>;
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
    { title: '生成人', dataIndex: 'createdBy', ellipsis: true },
    { title: '生成时间', dataIndex: 'createdAt', width: 180, render: formatTime },
    { title: '有效期至', dataIndex: 'expiresAt', width: 180, render: formatTime },
    {
      title: '操作',
      width: 90,
      render: (_, row) => (
        <Button size="small" danger disabled={busy} onClick={() => revoke(row)}>
          撤销
        </Button>
      ),
    },
  ];

  return (
    <>
      {modalContext}
      <Load state={state}>
        {(data) => {
          const members = data.deployer
            ? [{ id: 'deployer', username: data.deployer, role: 'ADMIN', active: true, deployer: true }, ...data.members]
            : data.members;
          return (
            <div className="settings-stack">
              <Panel
                title={data.teamName + ' · 成员管理'}
                badge={<StatusPill tone="muted">{members.length} 人</StatusPill>}
                extra={
                  <>
                    <Button type="primary" disabled={busy} onClick={invite}>
                      邀请成员
                    </Button>
                    <Button onClick={state.refresh} loading={!!state.refreshing}>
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
              <Panel title="待使用的邀请码" subtitle="完整邀请码只在生成时显示。忘记复制时，请撤销后重新生成。">
                <Table
                  rowKey="id"
                  dataSource={data.invites}
                  columns={inviteColumns}
                  tableLayout="fixed"
                  scroll={{ x: 600 }}
                  size="middle"
                  pagination={data.invites.length > 10 ? { pageSize: 10, showSizeChanger: false } : false}
                  locale={{ emptyText: '没有待使用的邀请码。' }}
                />
              </Panel>
              {data.canDissolve && (
                <p className="login-switch">
                  <Button type="link" danger onClick={() => setDissolving(true)}>
                    解散团队
                  </Button>
                </p>
              )}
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
