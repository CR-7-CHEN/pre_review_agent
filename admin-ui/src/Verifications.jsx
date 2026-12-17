import React, { useState } from 'react';
import { Button, Modal, Tag } from 'antd';
import { Load, StatusPill, useLoad } from './common.jsx';
import { agentLabel, formatReviewTime, location, prLabel, ruleLabel } from './findings.js';
import RecordTable from './RecordTable.jsx';

const outcomes = {
  CONFIRMED: { text: '通过', tone: 'success' },
  REJECTED: { text: '驳回', tone: 'danger' },
  SUGGESTION_FAILED: { text: '建议未通过', tone: 'warning' },
  INSUFFICIENT_EVIDENCE: { text: '证据不足', tone: 'warning' },
  FAILED: { text: '复审失败', tone: 'danger' },
};
const filters = [
  { key: 'ALL', label: '全部' },
  ...Object.entries(outcomes).map(([key, value]) => ({ key, label: value.text })),
];
const checks = [
  ['ruleCheck', '确实违反规则'],
  ['factCheck', '问题真实成立'],
  ['suggestionCheck', '修改建议正确'],
];
const checkLabels = {
  PASS: ['是', 'success'],
  FAIL: ['否', 'danger'],
  UNKNOWN: ['证据不足', 'warning'],
};

function Outcome({ status }) {
  const outcome = outcomes[status];
  return <StatusPill tone={outcome?.tone}>{outcome?.text || status}</StatusPill>;
}

function Attempt({ attempt, evidence, index }) {
  const generationFailed = index > 0 && attempt.suggestion == null;
  return (
    <section className="verification-attempt">
      <div className="section-head">
        <h3>{generationFailed ? '生成修正建议失败' : index ? '修正后复审' : '首次复审'}</h3>
        <Outcome status={attempt.status} />
      </div>
      <dl className="detail-meta">
        {checks.map(([key, label]) => {
          const [text, tone] = checkLabels[attempt[key]] || ['未完成', 'muted'];
          return (
            <div key={key}>
              <dt>{label}</dt>
              <dd><StatusPill tone={tone}>{text}</StatusPill></dd>
            </div>
          );
        })}
      </dl>
      <dl className="verification-notes">
        {!generationFailed && <>
          <dt>{index ? '修正建议' : '初审建议'}</dt>
          <dd>{attempt.suggestion}</dd>
        </>}
        <dt>复审理由</dt>
        <dd>{attempt.reason}</dd>
        {attempt.proof && attempt.proof !== evidence && (
          <>
            <dt>复审证据</dt>
            <dd><pre className="evidence">{attempt.proof}</pre></dd>
          </>
        )}
      </dl>
    </section>
  );
}

function VerificationDetail({ api, row }) {
  const path = '/api/admin/reviews/' + encodeURIComponent(row.reviewId) + '/verifications/' + row.index;
  const state = useLoad(api, path);
  return (
    <Load state={state}>
      {({ candidate, status, attempts, durationMs, published }) => (
        <>
          <div className="detail-title">
            <b>{prLabel(row)}</b>
            <Outcome status={status} />
          </div>
          <dl className="detail-meta">
            <div><dt>初审来源</dt><dd>{agentLabel(candidate.agent)}</dd></div>
            <div><dt>提交</dt><dd className="mono">{row.head.slice(0, 8)}</dd></div>
            <div><dt>复审耗时</dt><dd>{(durationMs / 1000).toFixed(2)} 秒</dd></div>
            <div><dt>发布状态</dt><dd>{published ? '已发布' : '未发布'}</dd></div>
          </dl>
          <div className={'finding ' + candidate.severity}>
            <div className="finding-head">
              <Tag className={'severity ' + candidate.severity}>{candidate.severity}</Tag>
              <span className="rule">{ruleLabel(candidate.rule)}</span>
            </div>
            <p className="location">{location(candidate)}</p>
            <p className="problem">{candidate.problem}</p>
            {candidate.evidence && <pre className="evidence">{candidate.evidence}</pre>}
          </div>
          {attempts.map((attempt, index) => (
            <Attempt key={index} attempt={attempt} evidence={candidate.evidence} index={index} />
          ))}
        </>
      )}
    </Load>
  );
}

export default function Verifications({ api, reviewId }) {
  const [selected, setSelected] = useState(null);
  const columns = [
    ...(!reviewId ? [{
      title: '仓库 / PR·MR',
      key: 'repository',
      width: '21%',
      render: (_, row) => (
        <Button type="link" className="record-link" onClick={() => setSelected(row)}>
          {prLabel(row)}
        </Button>
      ),
    }] : []),
    {
      title: '规则 / 初审来源',
      key: 'rule',
      width: '17%',
      render: (_, row) => (
        <div className="verification-rule">
          <b>{row.rule}</b>
          <small>{agentLabel(row.agent)}</small>
        </div>
      ),
    },
    {
      title: '代码位置',
      key: 'location',
      render: (_, row) => <span className="mono verification-path" title={location(row)}>{location(row)}</span>,
    },
    {
      title: '复审结果',
      dataIndex: 'status',
      width: 110,
      render: (status) => <Outcome status={status} />,
    },
    {
      title: '发布状态',
      dataIndex: 'published',
      width: 88,
      render: (published) => published ? '已发布' : <span className="sub">未发布</span>,
    },
    ...(!reviewId ? [{
      title: '评审时间',
      dataIndex: 'startedAt',
      width: 155,
      render: (value) => <span className="mono">{formatReviewTime(value)}</span>,
    }] : []),
    {
      title: '操作',
      key: 'actions',
      width: 78,
      render: (_, row) => <Button size="small" onClick={() => setSelected(row)}>查看</Button>,
    },
  ];
  return (
    <>
      <RecordTable
        api={api}
        kind="verifications"
        reviewId={reviewId}
        title="复查记录"
        filters={filters}
        columns={columns}
        searchHint={reviewId ? '搜索规则或代码路径…' : '搜索仓库、编号、规则或代码路径…'}
        emptyText={reviewId ? '本次评审没有复查记录。' : '暂无复查记录。'}
      />
      <Modal
        title="复查详情"
        width={760}
        centered
        className="review-modal"
        open={!!selected}
        onCancel={() => setSelected(null)}
        footer={null}
        destroyOnHidden
      >
        {selected && <VerificationDetail api={api} row={selected} />}
      </Modal>
    </>
  );
}
