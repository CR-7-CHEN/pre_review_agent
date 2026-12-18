import React, { useState } from 'react';
import { Button, Modal, Tabs, Tag } from 'antd';
import { Load, StatusPill, useLoad } from './common.jsx';
import {
  branchFlow,
  formatReviewTime,
  isLineLevel,
  location,
  prLabel,
  prStateLabel,
  repositoryLabel,
  ruleLabel,
  severityCounts,
  sortFindings,
  subagentLine,
} from './findings.js';

import RecordTable from './RecordTable.jsx';
import Verifications from './Verifications.jsx';

const labels = {
  SUCCESS: '评审完成',
  PARTIAL: '部分完成',
  FAILED: '评审失败',
};
const statusClass = {
  SUCCESS: 'success',
  PARTIAL: 'warning',
  FAILED: 'danger',
};
const FILTERS = [
  { key: 'ALL', label: '全部' },
  { key: 'SUCCESS', label: '评审完成' },
  { key: 'PARTIAL', label: '部分完成' },
  { key: 'FAILED', label: '评审失败' },
];

function State({ status }) {
  return (
    <StatusPill tone={statusClass[status] || 'muted'}>
      {labels[status] || status}
    </StatusPill>
  );
}

function PrState({ prState }) {
  const closed = prState === 'CLOSED';
  return (
    <span className={'pr-state ' + (closed ? 'closed' : 'open')}>
      {prStateLabel(prState)}
    </span>
  );
}

function StateGroup({ status, prState }) {
  return (
    <span className="state-group">
      <State status={status} />
      <PrState prState={prState} />
    </span>
  );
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
              <StateGroup status={r.status} prState={r.prState} />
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
            <Tabs
              items={[
                {
                  key: 'review',
                  label: '评审结果',
                  children: <ReviewResults findings={findings} discarded={discarded} subagents={subagents} status={r.status} />,
                },
                {
                  key: 'verifications',
                  label: '复查记录',
                  children: <Verifications api={api} reviewId={id} />,
                },
              ]}
            />
          </>
        );
      }}
    </Load>
  );
}

function ReviewResults({ findings, discarded, subagents, status }) {
  return (
    <>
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
          {status === 'SUCCESS'
            ? '未发现不符合项。'
            : status === 'PARTIAL'
              ? '本次没有已确认的意见，部分检查尚未完成。'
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
}

export default function Reviews({ api }) {
  const [selected, setSelected] = useState(null);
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
      width: '16%',
      align: 'center',
      render: (s, r) => <StateGroup status={s} prState={r.prState} />,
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
      title: '操作',
      key: 'note',
      width: '8%',
      align: 'center',
      render: (_, r) => (
        <Button size="small" onClick={() => setSelected(r.id)}>
          查看
        </Button>
      ),
    },
  ];

  return (
    <>
      <RecordTable
        api={api}
        kind="reviews"
        title="评审记录"
        filters={FILTERS}
        columns={columns}
        searchHint="搜索仓库、分支、编号或提交…"
        emptyText="暂无评审记录。"
      />
      <Modal
        title="评审详情"
        width={860}
        open={!!selected}
        onCancel={() => setSelected(null)}
        footer={null}
        destroyOnHidden
        centered
        className="review-modal"
      >
        {selected && <Details api={api} id={selected} />}
      </Modal>
    </>
  );
}
