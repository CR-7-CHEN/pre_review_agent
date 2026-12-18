import React, { useEffect, useState } from 'react';
import { Button, Empty, Input, Table } from 'antd';
import { Load, Panel, useLoad } from './common.jsx';
import { recordPath } from './findings.js';

const PAGE_SIZE = 10;

export default function RecordTable({
  api, kind, title, filters, columns, searchHint, emptyText, reviewId,
}) {
  const [page, setPage] = useState(1);
  const [status, setStatus] = useState('ALL');
  const [keyword, setKeyword] = useState('');
  const [sync, setSync] = useState(false);
  const state = useLoad(api, recordPath(kind, {
    page, size: PAGE_SIZE, status, keyword, reviewId, sync,
  }));
  const { data } = state;
  const counts = data?.counts;
  const showCounts = kind === 'verifications' && counts;
  useEffect(() => {
    if (data?.page === page && !data.items.length && page > 1) {
      setPage(Math.max(1, Math.ceil(data.total / PAGE_SIZE)));
    }
  }, [data, page]);

  const table = (
    <>
      <div className="reviews-toolbar">
        <div className="filter-pills" role="group" aria-label={'筛选' + title}>
          {filters.map(({ key, label }) => (
            <button
              key={key}
              type="button"
              aria-pressed={key === status}
              className={status === key ? 'filter-pill active' : 'filter-pill'}
              onClick={() => {
                setSync(false);
                setPage(1);
                setStatus(key);
              }}
            >
              {label}
              {showCounts && (
                <span className="filter-count">
                  {key === 'ALL'
                    ? Object.values(counts).reduce((sum, count) => sum + count, 0)
                    : counts[key] || 0}
                </span>
              )}
            </button>
          ))}
        </div>
        <Input
          allowClear
          aria-label={'搜索' + title}
          className="reviews-search"
          placeholder={searchHint}
          value={keyword}
          onChange={(event) => {
            setSync(false);
            setPage(1);
            setKeyword(event.target.value);
          }}
        />
      </div>
      <Load state={state}>
        {(result) => (
          <Table
            rowKey="id"
            dataSource={result.items}
            loading={!!state.refreshing}
            columns={columns}
            tableLayout="fixed"
            scroll={{ x: reviewId ? 680 : 960 }}
            size="middle"
            pagination={{
              current: result.page,
              pageSize: PAGE_SIZE,
              total: result.total,
              showTotal: (total) => '共 ' + total + ' 条',
              showSizeChanger: false,
              hideOnSinglePage: false,
              onChange: (nextPage) => {
                setSync(false);
                setPage(nextPage);
              },
            }}
            locale={{
              emptyText: (
                <Empty
                  image={Empty.PRESENTED_IMAGE_SIMPLE}
                  description={keyword.trim() || status !== 'ALL' ? '没有匹配的记录。' : emptyText}
                />
              ),
            }}
          />
        )}
      </Load>
    </>
  );

  if (reviewId) return table;
  return (
    <Panel
      title={title}
      extra={
        <Button
          onClick={() => {
            if (kind === 'reviews' && !sync) setSync(true);
            else state.refresh();
          }}
          loading={!!(state.loading || state.refreshing)}
        >
          刷新记录
        </Button>
      }
    >
      {table}
    </Panel>
  );
}
