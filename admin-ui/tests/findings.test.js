import test from 'node:test';
import assert from 'node:assert/strict';
import {
  branchFlow,
  recordPath,
  location,
  prLabel,
  prStateLabel,
  ruleLabel,
  severityCounts,
  sortFindings,
  subagentLine,
} from '../src/findings.js';

test('评审与复查分页传递筛选条件，复查可以限定到单次评审', () => {
  const url = (kind, params) => new URL(recordPath(kind, params), 'http://localhost');
  const filters = { page: 3, size: 10, status: 'PARTIAL', keyword: ' fix/+ #7 ' };
  const reviews = url('reviews', filters);
  assert.equal(reviews.pathname, '/api/admin/reviews');
  assert.deepEqual(Object.fromEntries(reviews.searchParams), {
    page: '3', size: '10', status: 'PARTIAL', keyword: 'fix/+ #7',
  });
  const checks = url('verifications', { ...filters, status: 'REJECTED', reviewId: 'a-1', sync: true });
  assert.equal(checks.pathname, '/api/admin/verifications');
  assert.equal(checks.searchParams.get('reviewId'), 'a-1');
  assert.equal(checks.searchParams.get('status'), 'REJECTED');
  assert.equal(checks.searchParams.get('page'), '3');
  assert.equal(checks.searchParams.get('sync'), null);
  const syncedReviews = url('reviews', { ...filters, sync: true });
  assert.equal(syncedReviews.searchParams.get('sync'), 'true');
});

const line = (severity, path, n, rule = 'R1') => ({ severity, rule, path, line: n, problem: 'p' });
const pr = (severity, files, rule = 'R5') => ({ severity, rule, files, problem: 'p' });

test('意见按严重度 P0→P2 排序，同级时行级在前并按文件、行号排列', () => {
  const sorted = sortFindings([
    pr('P1', ['b.js']),
    line('P2', 'a.js', 3),
    line('P1', 'b.js', 9),
    line('P1', 'a.js', 20),
    line('P1', 'a.js', 4),
    line('P0', 'z.js', 1, 'R2'),
  ]);
  assert.deepEqual(
    sorted.map((f) => f.severity + ' ' + location(f)),
    ['P0 z.js:1', 'P1 a.js:4', 'P1 a.js:20', 'P1 b.js:9', 'P1 b.js', 'P2 a.js:3'],
  );
});

test('排序不修改原数组', () => {
  const input = [line('P2', 'a.js', 1), line('P0', 'b.js', 1)];
  sortFindings(input);
  assert.equal(input[0].severity, 'P2');
});

test('只统计出现过的严重度，顺序固定', () => {
  assert.deepEqual(severityCounts([line('P2', 'a', 1), line('P0', 'a', 2), line('P2', 'b', 1)]), [
    { severity: 'P0', count: 1 },
    { severity: 'P2', count: 2 },
  ]);
  assert.deepEqual(severityCounts([]), []);
});

test('位置：行级显示文件:行号，PR 级显示涉及文件，没有文件时显示 PR 整体', () => {
  assert.equal(location(line('P1', 'src/a.js', 12)), 'src/a.js:12');
  assert.equal(location({ severity: 'P1', path: 'src/a.js' }), 'src/a.js');
  assert.equal(location(pr('P1', ['a.js', 'b.js'])), 'a.js、b.js');
  assert.equal(location(pr('P1', [])), 'PR 整体');
});

test('规则编号附带中文名称，仓库规则带前缀，未知编号原样显示', () => {
  assert.equal(ruleLabel('R2'), 'R2 硬编码密钥');
  assert.equal(ruleLabel('R7'), 'R7 正确性与边界条件');
  assert.equal(ruleLabel('R8'), 'R8 异常处理与可观测性');
  assert.equal(ruleLabel('R9'), 'R9 并发、事务与资源管理');
  assert.equal(ruleLabel('R10'), 'R10 性能与兼容性');
  assert.equal(ruleLabel('R11'), 'R11');
  assert.equal(ruleLabel('REPO:team-tx'), '仓库规则 team-tx');
});

test('记录标识：GitHub 显示 #编号，GitLab 显示 !编号并标注平台，旧记录按 GitHub 处理', () => {
  assert.equal(prLabel({ repository: 'owner/repo', number: 3, platform: 'GITHUB' }), 'owner/repo #3');
  assert.equal(prLabel({ repository: 'owner/repo', number: 3 }), 'owner/repo #3');
  assert.equal(prLabel({ repository: 'group/sub/app', number: 7, platform: 'GITLAB' }), 'GitLab · group/sub/app !7');
  assert.equal(prLabel({ repository: 'group/sub/app', number: 7, platform: 'GITLAB', gitlabOrigin: 'https://team.example' }), 'GitLab · team.example/group/sub/app !7');
});

test('子智能体执行情况：完成、跳过、失败、已取消分别显示状态和原因，旧记录没有 status 时按 skipped 推断', () => {
  const base = { durationMs: 1500, modelCalls: 3, findingCount: 2 };
  assert.deepEqual(subagentLine({ ...base, name: 'security', status: 'SUCCESS' }), {
    name: '安全（R2）', status: 'SUCCESS', text: '3 次调用 · 1.5 秒 · 产出 2 条',
  });
  assert.deepEqual(subagentLine({ ...base, name: 'testing', skipped: true, skipReason: '纯文档改动跳过' }), {
    name: '测试覆盖（R5）', status: 'SKIPPED', text: '已跳过（纯文档改动跳过）',
  });
  assert.deepEqual(subagentLine({ ...base, name: 'style', status: 'FAILED', failure: '模型轮数已达上限（12 轮），未产出有效结果' }), {
    name: '风格与聚焦', status: 'FAILED', text: '失败：模型轮数已达上限（12 轮），未产出有效结果 · 3 次调用 · 1.5 秒',
  });
  assert.deepEqual(subagentLine({ ...base, name: 'team', status: 'CANCELLED', failure: '因「风格与聚焦」失败已取消' }), {
    name: '仓库专属规则', status: 'CANCELLED', text: '已取消：因「风格与聚焦」失败已取消 · 3 次调用 · 1.5 秒',
  });
  assert.equal(subagentLine({ ...base, name: 'security', skipped: false }).status, 'SUCCESS');
});

test('分支流向：同时存在源分支与目标分支时显示箭头，兼容旧记录缺省值', () => {
  assert.equal(branchFlow({ sourceBranch: 'feature/login', targetBranch: 'main' }), 'feature/login → main');
  assert.equal(branchFlow({ sourceBranch: 'feature/only' }), 'feature/only');
  assert.equal(branchFlow({ targetBranch: 'main' }), 'main');
  assert.equal(branchFlow({}), '');
});

test('PR 状态文案：CLOSED 显示 PR已关闭，其余情况显示 PR未关闭', () => {
  assert.equal(prStateLabel('CLOSED'), 'PR已关闭');
  assert.equal(prStateLabel('OPEN'), 'PR未关闭');
  assert.equal(prStateLabel(undefined), 'PR未关闭');
  assert.equal(prStateLabel(null), 'PR未关闭');
});