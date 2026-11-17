import React, { useState } from 'react';
import { Button, Drawer, Empty, Table, Tag } from 'antd';
import { Load, Panel, useLoad } from './common.jsx';
const labels = { SUCCESS: '评审完成', FAILED: '评审失败', CANCELLED: '已取消' };
const statusClass = {
  SUCCESS: 'success',
  FAILED: 'danger',
  CANCELLED: 'muted',
};
function State({ status }) {
  return (
    <span className={'state ' + (statusClass[status] || 'muted')}>
      <i />
      {labels[status] || status}
    </span>
  );
}
const time = (value) =>
  new Intl.DateTimeFormat('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).format(new Date(value));
function Finding({ item }) {
  return (
    <li className="finding">
      <div>
        <Tag className={'severity ' + item.severity}>{item.severity}</Tag>
        <span className="rule">{item.rule}</span>
        <span className="location">
          {item.path
            ? item.path + (item.line ? ':' + item.line : '')
            : (item.files || []).join('、') || 'PR 整体'}
        </span>
      </div>
      <p>{item.problem}</p>
    </li>
  );
}
function Details({ api, id }) {
  const state = useLoad(api, '/api/admin/reviews/' + encodeURIComponent(id));
  return (
    <Load state={state}>
      {(r) => (
        <>
          <div className="detail-title">
            <b>
              {r.repository} #{r.number}
            </b>
            <State status={r.status} />
          </div>
          <p className="mono sub">{r.head}</p>
          <dl className="detail-meta">
            <div>
              <dt>评审时间</dt>
              <dd>{time(r.startedAt)}</dd>
            </div>
            <div>
              <dt>耗时</dt>
              <dd>{(r.durationMs / 1000).toFixed(1)} 秒</dd>
            </div>
            <div>
              <dt>模型调用</dt>
              <dd>{r.modelCalls} 次</dd>
            </div>
          </dl>
          {r.failure && (
            <div
              className={
                'feedback ' + (r.status === 'SUCCESS' ? 'warning' : 'error')
              }
              role="alert"
            >
              {r.failure}
            </div>
          )}
          <h3>
            不符合项 <span>{r.findings.length}</span>
          </h3>
          {r.findings.length ? (
            <ol className="findings">
              {r.findings.map((f, i) => (
                <Finding key={i} item={f} />
              ))}
            </ol>
          ) : (
            <p className="sub">
              {r.status === 'SUCCESS'
                ? '未发现不符合项'
                : '本次没有已发布的意见。'}
            </p>
          )}
          <h3>
            被丢弃的意见 <span>{r.discarded.length}</span>
          </h3>
          {r.discarded.length ? (
            <ul className="discarded">
              {r.discarded.map((reason, i) => (
                <li key={i}>{reason}</li>
              ))}
            </ul>
          ) : (
            <p className="sub">没有被丢弃的意见。</p>
          )}
        </>
      )}
    </Load>
  );
}
export default function Reviews({ api }) {
  const state = useLoad(api, '/api/admin/reviews'),
    [selected, setSelected] = useState(null);
  const columns = [
    {
      title: '仓库 / PR',
      key: 'repository',
      width: 250,
      render: (_, r) => (
        <Button
          type="link"
          className="record-link"
          onClick={() => setSelected(r.id)}
        >
          <span>{r.repository}</span>
          <span className="sub">#{r.number}</span>
        </Button>
      ),
    },
    {
      title: '提交',
      dataIndex: 'head',
      width: 98,
      render: (s) => <span className="mono">{s.slice(0, 8)}</span>,
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 120,
      render: (s) => <State status={s} />,
    },
    { title: '意见', dataIndex: 'findingCount', align: 'right', width: 65 },
    {
      title: '耗时',
      dataIndex: 'durationMs',
      align: 'right',
      width: 85,
      render: (v) => (v / 1000).toFixed(1) + 's',
    },
    { title: '时间', dataIndex: 'startedAt', width: 125, render: time },
    {
      title: '失败原因 / 备注',
      dataIndex: 'failure',
      width: 180,
      render: (v) => v || '无',
    },
  ];
  return (
    <Panel
      n="04"
      title="评审记录"
      subtitle="查看每次评审的结果、意见与丢弃原因。"
      extra={
        <Button onClick={state.refresh} loading={state.loading}>
          刷新记录
        </Button>
      }
    >
      <Load state={state}>
        {(rows) => (
          <Table
            rowKey="id"
            dataSource={rows}
            columns={columns}
            scroll={{ x: 923 }}
            size="middle"
            pagination={{
              pageSize: 10,
              showSizeChanger: false,
              hideOnSinglePage: true,
            }}
            locale={{
              emptyText: (
                <Empty
                  image={Empty.PRESENTED_IMAGE_SIMPLE}
                  description="暂无评审记录。收到符合条件的 PR 事件后，记录会出现在这里。"
                />
              ),
            }}
          />
        )}
      </Load>
      <Drawer
        title="评审详情"
        width={580}
        open={!!selected}
        onClose={() => setSelected(null)}
        destroyOnHidden
      >
        {selected && <Details api={api} id={selected} />}
      </Drawer>
    </Panel>
  );
}
