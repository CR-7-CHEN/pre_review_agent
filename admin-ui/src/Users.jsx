import React, { useEffect, useState } from 'react';
import { Button, Empty, Input, Modal, Table, Typography } from 'antd';
import { Load, Note, Panel, StatusPill, useLoad } from './common.jsx';
import { accountsPath } from './account.js';

const PAGE_SIZE = 10;

function accountState(row) {
  if (!row.spaceActive) return { tone: 'danger', text: '空间已停用' };
  return row.active ? { tone: 'success', text: '正常' } : { tone: 'warning', text: '账号已停用' };
}

export default function Users({ api }) {
  const [page, setPage] = useState(1);
  const [keyword, setKeyword] = useState('');
  const [busy, setBusy] = useState(null);
  const [note, setNote] = useState(null);
  const [modal, modalContext] = Modal.useModal();
  const state = useLoad(api, accountsPath({ page, size: PAGE_SIZE, keyword }));
  const { data } = state;

  useEffect(() => {
    if (data?.page === page && !data.items.length && page > 1)
      setPage(Math.max(1, Math.ceil(data.total / PAGE_SIZE)));
  }, [data, page]);

  async function run(row, action, successText) {
    setBusy(row.id);
    setNote(null);
    try {
      const result = await action();
      if (successText) setNote({ kind: 'success', text: successText });
      state.refresh();
      return result;
    } catch (error) {
      setNote({ kind: 'error', text: error.message });
      return null;
    } finally {
      setBusy(null);
    }
  }

  const confirm = (title, content, okText, danger = true) =>
    modal.confirm({ title, content, okText, cancelText: '取消', okButtonProps: { danger } });

  async function toggleAccount(row) {
    if (
      row.active &&
      !(await confirm(`停用账号「${row.username}」？`, '对方会立即退出且不能登录，空间里的评审照常进行。', '停用账号'))
    )
      return;
    await run(
      row,
      () => api.put(`/api/admin/operator/accounts/${row.id}/status`, { active: !row.active }),
      `已${row.active ? '停用' : '恢复'}账号「${row.username}」。`,
    );
  }

  async function toggleSpace(row) {
    if (
      row.spaceActive &&
      !(await confirm(
        `停用「${row.spaceName}」的空间？`,
        '该空间全部账号不能使用，正在进行和排队的评审会取消，也不再接收新的 PR。',
        '停用空间',
      ))
    )
      return;
    await run(
      row,
      () => api.put(`/api/admin/operator/spaces/${row.spaceId}/status`, { active: !row.spaceActive }),
      `已${row.spaceActive ? '停用' : '恢复'}「${row.spaceName}」的空间。`,
    );
  }

  async function reset(row) {
    if (
      !(await confirm(`重置「${row.username}」的密码？`, '原密码立即失效，对方需要用临时密码登录并修改密码。', '重置密码'))
    )
      return;
    const result = await run(row, () => api.post(`/api/admin/operator/accounts/${row.id}/reset-password`, {}));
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

  const columns = [
    { title: '用户名', dataIndex: 'username', width: 130, ellipsis: true },
    { title: '手机号', dataIndex: 'phone', width: 120 },
    { title: '空间', dataIndex: 'spaceName', width: 130, ellipsis: true },
    { title: '类型', dataIndex: 'spaceType', width: 64, render: (type) => (type === 'TEAM' ? '团队' : '个人') },
    { title: '角色', dataIndex: 'role', width: 74, render: (role) => (role === 'ADMIN' ? '管理员' : '员工') },
    {
      title: '注册时间',
      dataIndex: 'createdAt',
      width: 160,
      render: (time) => new Date(time).toLocaleString('zh-CN', { hour12: false }),
    },
    {
      title: '状态',
      width: 120,
      render: (_, row) => {
        const current = accountState(row);
        return <StatusPill tone={current.tone}>{current.text}</StatusPill>;
      },
    },
    {
      title: '操作',
      width: 262,
      render: (_, row) => (
        <div className="row-actions">
          {row.role === 'ADMIN' && (
            <Button size="small" disabled={busy !== null} onClick={() => reset(row)}>
              重置密码
            </Button>
          )}
          <Button size="small" danger={row.active} disabled={busy !== null} onClick={() => toggleAccount(row)}>
            {row.active ? '停用账号' : '恢复账号'}
          </Button>
          {row.spaceId !== 1 && (
            <Button size="small" danger={row.spaceActive} disabled={busy !== null} onClick={() => toggleSpace(row)}>
              {row.spaceActive ? '停用空间' : '恢复空间'}
            </Button>
          )}
        </div>
      ),
    },
  ];

  return (
    <Panel
      title="用户管理"
      extra={
        <Button onClick={state.refresh} loading={!!(state.loading || state.refreshing)}>
          刷新
        </Button>
      }
    >
      {modalContext}
      <div className="reviews-toolbar">
        <Input
          allowClear
          aria-label="搜索用户"
          className="reviews-search"
          placeholder="搜索用户名，或输入完整手机号"
          value={keyword}
          onChange={(event) => {
            setPage(1);
            setKeyword(event.target.value);
          }}
        />
      </div>
      <Note value={note} />
      <Load state={state}>
        {(result) => (
          <Table
            rowKey="id"
            dataSource={result.items}
            loading={!!state.refreshing}
            columns={columns}
            tableLayout="fixed"
            scroll={{ x: 1060 }}
            size="middle"
            pagination={{
              current: result.page,
              pageSize: PAGE_SIZE,
              total: result.total,
              showTotal: (total) => '共 ' + total + ' 个账号',
              showSizeChanger: false,
              onChange: setPage,
            }}
            locale={{
              emptyText: (
                <Empty
                  image={Empty.PRESENTED_IMAGE_SIMPLE}
                  description={keyword.trim() ? '没有匹配的账号。' : '还没有注册账号。'}
                />
              ),
            }}
          />
        )}
      </Load>
    </Panel>
  );
}
