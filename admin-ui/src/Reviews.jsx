import React, { useEffect, useState } from 'react';
import { Button, Empty, Input, Modal, Table, Tag } from 'antd';
import { Load, Panel, StatusPill, useLoad } from './common.jsx';
import {
  branchFlow,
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
const labels = {
  SUCCESS: '评审完成',
  PARTIAL: '部分完成',
  FAILED: '评审失败',
  CANCELLED: '已取消',
};
const statusClass = {
  SUCCESS: 'success',
  PARTIAL: 'warning',
  FAILED: 'danger',
  CANCELLED: 'muted',
};
const FILTERS = [
  { key: 'ALL', label: '全部' },
  { key: 'SUCCESS', label: '评审完成' },
  { key: 'PARTIAL', label: '部分完成' },
  { key: 'FAILED', label: '评审失败' },
  { key: 'CANCELLED', label: '已取消' },
];

function State({ status }) {
  return (
    <StatusPill tone={statusClass[status] || 'muted'}>
      {labels[status] || status}
    </StatusPill>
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

function BranchFlow({ record }) {
  const flow = branchFlow(record);
  if (!flow) return <span className="sub">—</span>;
  if (record.sourceBranch && record.targetBranch) {
    return (
      <span className="branch-flow" title={flow}>
        <span className="branch-chip mono">{record.sourceBranch}</span>
        <span className="branch-arrow" aria-hidden="true">→</span>
        <span className="branch-chip mono">{record.targetBranch}</span>
      </span>
    );
  }
  return <span className="branch-chip mono" title={flow}>{flow}</span>;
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
              {branchFlow(r) && (
                <div className="detail-meta-branch">
                  <dt>分支流向</dt>
                  <dd>
                    <BranchFlow record={r} />
                  </dd>
                </div>
              )}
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
                  'feedback ' +
                  (r.status === 'SUCCESS' || r.status === 'PARTIAL'
                    ? 'warning'
                    : 'error')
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
                <ul className="subagents">
                  {subagents.map((s) => {
                    const line = subagentLine(s);
                    return (
                      <li key={s.name} className={line.status.toLowerCase()}>
                        <span className="subagent-name">{line.name}</span>
                        <span className="subagent-text">{line.text}</span>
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
    [shown, setShown] = useState(null),
    [statusFilter, setStatusFilter] = useState('ALL'),
    [keyword, setKeyword] = useState('');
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

  const filterItems = (items) => {
    const q = keyword.trim().toLowerCase();
    return (items || []).filter((r) => {
      if (statusFilter !== 'ALL' && r.status !== statusFilter) return false;
      if (!q) return true;
      return (
        (r.repository || '').toLowerCase().includes(q) ||
        (r.sourceBranch || '').toLowerCase().includes(q) ||
        (r.targetBranch || '').toLowerCase().includes(q) ||
        String(r.number || '').includes(q) ||
        (r.head || '').toLowerCase().includes(q) ||
        (r.failure || '').toLowerCase().includes(q)
      );
    });
  };

  const columns = [
    {
      title: '仓库 / PR·MR',
      key: 'repository',
      width: '21%',
      render: (_, r) => (
        <Button
          type="link"
          className="record-link"
          onClick={() => setSelected(r.id)}
        >
          <span className="record-repo">
            <span className="platform-chip">
              {r.platform === 'GITLAB' ? 'GL' : 'GH'}
            </span>
            <span className="record-name">{repositoryLabel(r)}</span>
          </span>
          <span className="record-pr mono">
            {(r.platform === 'GITLAB' ? '!' : '#') + r.number}
          </span>
        </Button>
      ),
    },
    {
      title: '分支',
      key: 'branch',
      width: '18%',
      render: (_, r) => <BranchFlow record={r} />,
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: '10%',
      align: 'center',
      render: (s) => <State status={s} />,
    },
    {
      title: '提交',
      dataIndex: 'head',
      width: '9%',
      align: 'center',
      render: (s) => <span className="mono sha-chip">{s.slice(0, 8)}</span>,
    },
    {
      title: '意见',
      dataIndex: 'findingCount',
      width: '7%',
      align: 'center',
      render: (n) => (
        <span className={n > 0 ? 'count-num active' : 'count-num'}>{n}</span>
      ),
    },
    {
      title: '耗时',
      dataIndex: 'durationMs',
      width: '8%',
      align: 'center',
      render: (v) => <span className="mono">{(v / 1000).toFixed(1)}s</span>,
    },
    {
      title: '评审时间',
      dataIndex: 'startedAt',
      width: '13%',
      align: 'center',
      render: (v) => <span className="mono">{formatReviewTime(v)}</span>,
    },
    {
      title: '说明 / 操作',
      key: 'note',
      width: '14%',
      align: 'center',
      render: (_, r) => (
        <div className="record-note-cell">
          {r.failure && (
            <span className="record-failure" title={r.failure}>
              {r.failure}
            </span>
          )}
          <Button size="small" onClick={() => setSelected(r.id)}>
            查看
          </Button>
        </div>
      ),
    },
  ];

  return (
    <Panel
      title="评审记录"
      subtitle="按时间倒序展示所有 PR / MR 自动评审记录，点击任意一行查看行级证据与子智能体明细。"
      extra={
        <Button onClick={state.refresh} loading={!!(state.loading || state.refreshing)}>
          刷新记录
        </Button>
      }
    >
      <div className="reviews-toolbar">
        <div className="filter-pills" role="group" aria-label="按状态筛选">
          {FILTERS.map((f) => (
            <button
              key={f.key}
              type="button"
              className={
                statusFilter === f.key ? 'filter-pill active' : 'filter-pill'
              }
              onClick={() => setStatusFilter(f.key)}
            >
              {f.label}
            </button>
          ))}
        </div>
        <Input
          allowClear
          className="reviews-search"
          placeholder="搜索本页仓库、分支、编号或提交…"
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
        />
      </div>
      <Load state={shown && !state.error ? { data: shown } : state}>
        {(data) => {
          const rows = filterItems(data.items);
          return (
            <Table
              rowKey="id"
              dataSource={rows}
              loading={!!(state.loading || state.refreshing)}
              columns={columns}
              tableLayout="fixed"
              scroll={{ x: 960 }}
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
                    description={
                      data.items.length > 0
                        ? '当前筛选条件下没有匹配的评审记录。'
                        : '暂无评审记录。收到符合条件的 PR 事件后，记录会出现在这里。'
                    }
                  />
                ),
              }}
            />
          );
        }}
      </Load>
      <Modal
        title="评审详情"
        width={740}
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
