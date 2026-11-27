import React, { useEffect, useState } from 'react';
import { Button, Empty, Modal, Table, Tag } from 'antd';
import { Load, Panel, useLoad } from './common.jsx';
import {
  isLineLevel,
  location,
  prLabel,
  repositoryLabel,
  ruleLabel,
  severityCounts,
  sortFindings,
  subagentLine,
} from './findings.js';
const PAGE_SIZE = 10;
const labels = { SUCCESS: '评审完成', PARTIAL: '部分完成', FAILED: '评审失败', CANCELLED: '已取消' };
const statusClass = {
  SUCCESS: 'success',
  PARTIAL: 'warning',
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
function formatReviewTime(value) {
  const date = new Date(value);
  const year = String(date.getFullYear()).padStart(4, '0');
  const [month, day, hour, minute] = [
    date.getMonth() + 1,
    date.getDate(),
    date.getHours(),
    date.getMinutes(),
  ].map((part) => String(part).padStart(2, '0'));
  return `${year}-${month}-${day} ${hour}:${minute}`;
}
function Finding({ item }) {
  return (
    <li className={'finding ' + item.severity}>
      <div className="finding-head">
        <Tag className={'severity ' + item.severity}>{item.severity}</Tag>
        <span className="rule">{ruleLabel(item.rule)}</span>
        <span className="scope">{isLineLevel(item) ? '行级' : 'PR 级'}</span>
      </div>
      <p className="location">{location(item)}</p>
      <p className="problem">{item.problem}</p>
      {item.evidence && <pre className="evidence">{item.evidence}</pre>}
    </li>
  );
}
function Details({ api, id }) {
  const state = useLoad(api, '/api/admin/reviews/' + encodeURIComponent(id));
  return (
    <Load state={state}>
      {(r) => {
        const findings = sortFindings(r.findings || []),
          discarded = r.discarded || [],
          subagents = r.subagents || [];
        return (
          <>
            <div className="detail-title">
              <b>{prLabel(r)}</b>
              <State status={r.status} />
            </div>
            <dl className="detail-meta">
              <div>
                <dt>评审时间</dt>
                <dd>{formatReviewTime(r.startedAt)}</dd>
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
                  'feedback ' + (r.status === 'SUCCESS' || r.status === 'PARTIAL' ? 'warning' : 'error')
                }
                role="alert"
              >
                {r.failure}
              </div>
            )}
            <div className="section-head">
              <h3>
                评审意见 <span>{findings.length}</span>
              </h3>
              <div className="severity-counts">
                {severityCounts(findings).map((c) => (
                  <Tag key={c.severity} className={'severity ' + c.severity}>
                    {c.severity} × {c.count}
                  </Tag>
                ))}
              </div>
            </div>
            {findings.length ? (
              <ol className="findings">
                {findings.map((f, i) => (
                  <Finding key={i} item={f} />
                ))}
              </ol>
            ) : (
              <p className="sub empty-note">
                {r.status === 'SUCCESS'
                  ? '未发现不符合项。'
                  : r.status === 'PARTIAL'
                    ? '已完成维度未发现不符合项。'
                    : '本次没有已发布的意见。'}
              </p>
            )}
            <div className="section-head">
              <h3>
                被丢弃的意见 <span>{discarded.length}</span>
              </h3>
            </div>
            {discarded.length ? (
              <ul className="discarded">
                {discarded.map((reason, i) => (
                  <li key={i}>{reason}</li>
                ))}
              </ul>
            ) : (
              <p className="sub empty-note">没有被丢弃的意见。</p>
            )}
            {subagents.length > 0 && (
              <>
                <div className="section-head">
                  <h3>
                    子智能体执行 <span>{subagents.length}</span>
                  </h3>
                </div>
                <ul className="discarded subagents">
                  {subagents.map((s) => {
                    const line = subagentLine(s);
                    return (
                      <li key={s.name} className={line.status.toLowerCase()}>
                        {line.name + '：' + line.text}
                      </li>
                    );
                  })}
                </ul>
              </>
            )}
          </>
        );
      }}
    </Load>
  );
}
export default function Reviews({ api }) {
  const [page, setPage] = useState(1),
    [selected, setSelected] = useState(null),
    [shown, setShown] = useState(null);
  const state = useLoad(
    api,
    '/api/admin/reviews?page=' + page + '&size=' + PAGE_SIZE,
  );
  useEffect(() => {
    const data = state.data;
    if (!data) return;
    if (data.items.length === 0 && data.total > 0 && page > 1)
      setPage(Math.ceil(data.total / PAGE_SIZE));
    else setShown(data);
  }, [state.data, page]);
  const columns = [
    {
      title: '仓库 / PR·MR',
      key: 'repository',
      width: 250,
      render: (_, r) => (
        <Button
          type="link"
          className="record-link"
          onClick={() => setSelected(r.id)}
        >
          <span>
            {repositoryLabel(r)}
          </span>
          <span className="sub">
            {(r.platform === 'GITLAB' ? '!' : '#') + r.number}
          </span>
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
    { title: '意见', dataIndex: 'findingCount', width: 65 },
    {
      title: '耗时',
      dataIndex: 'durationMs',
      width: 85,
      render: (v) => (v / 1000).toFixed(1) + 's',
    },
    { title: '时间', dataIndex: 'startedAt', width: 152, render: formatReviewTime },
    {
      title: '失败原因 / 备注',
      key: 'note',
      width: 180,
      render: (_, r) => (
        <Button size="small" onClick={() => setSelected(r.id)}>
          查看
        </Button>
      ),
    },
  ].map((column) => ({ ...column, align: 'center' }));
  return (
    <Panel
      n="05"
      title="评审记录"
      extra={
        <Button onClick={state.refresh} loading={state.loading}>
          刷新记录
        </Button>
      }
    >
      <Load state={shown && !state.error ? { data: shown } : state}>
        {(data) => (
          <Table
            rowKey="id"
            dataSource={data.items}
            loading={!!state.loading}
            columns={columns}
            scroll={{ x: 950 }}
            size="middle"
            pagination={{
              current: page,
              pageSize: PAGE_SIZE,
              total: data.total,
              showSizeChanger: false,
              hideOnSinglePage: true,
              onChange: setPage,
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
      <Modal
        title="评审详情"
        width={720}
        open={!!selected}
        onCancel={() => setSelected(null)}
        footer={null}
        destroyOnHidden
        centered
        className="review-modal"
      >
        {selected && <Details api={api} id={selected} />}
      </Modal>
    </Panel>
  );
}
