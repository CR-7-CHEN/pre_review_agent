const SEVERITIES = ['P0', 'P1', 'P2'];
const RULE_NAMES = {
  R1: '补丁式修复',
  R2: '硬编码密钥',
  R3: '改动不聚焦',
  R4: '不遵循风格或重复造轮子',
  R5: '缺少测试',
  R6: '多余功能或注释',
  R7: '正确性与边界条件',
  R8: '异常处理与可观测性',
  R9: '并发、事务与资源管理',
  R10: '性能与兼容性',
};
const rank = (severity) => {
  const i = SEVERITIES.indexOf(severity);
  return i < 0 ? SEVERITIES.length : i;
};
export const isLineLevel = (f) => !!f.path;
export function location(f) {
  if (f.path) return f.path + (f.line ? ':' + f.line : '');
  return (f.files || []).join('、') || 'PR 整体';
}
export function repositoryLabel(record) {
  if (record.platform !== 'GITLAB') return record.repository;
  const host = record.gitlabOrigin ? record.gitlabOrigin.replace(/^https?:\/\//, '') + '/' : '';
  return 'GitLab · ' + host + record.repository;
}
export function prLabel(record) {
  return repositoryLabel(record) + (record.platform === 'GITLAB' ? ' !' : ' #') + record.number;
}
export function branchFlow(record) {
  const src = (record?.sourceBranch || '').trim();
  const dst = (record?.targetBranch || '').trim();
  if (src && dst) return `${src} → ${dst}`;
  return src || dst || '';
}
export function prStateLabel(prState) {
  return prState === 'CLOSED' ? 'PR已关闭' : 'PR未关闭';
}
export function ruleLabel(rule) {
  if (typeof rule === 'string' && rule.startsWith('REPO:')) {
    return '仓库规则 ' + rule.slice(5);
  }
  return RULE_NAMES[rule] ? rule + ' ' + RULE_NAMES[rule] : rule;
}
export function sortFindings(findings) {
  return [...findings].sort(
    (a, b) =>
      rank(a.severity) - rank(b.severity) ||
      Number(isLineLevel(b)) - Number(isLineLevel(a)) ||
      location(a).localeCompare(location(b), 'en', { numeric: true }),
  );
}
const SUBAGENT_NAMES = {
  security: '安全（R2）',
  testing: '测试覆盖（R5）',
  style: '风格与聚焦',
  team: '仓库专属规则',
  system: '敏感文件检查',
  verifier: '独立复审',
};
export function agentLabel(name) {
  return SUBAGENT_NAMES[name] || name || '—';
}
export function subagentLine(s) {
  const name = agentLabel(s.name);
  const status = s.status || (s.skipped ? 'SKIPPED' : 'SUCCESS');
  const stats = s.modelCalls + ' 次调用 · ' + (s.durationMs / 1000).toFixed(1) + ' 秒';
  if (status === 'SKIPPED')
    return { name, status, text: '已跳过（' + (s.skipReason || '无需执行') + '）' };
  if (status === 'FAILED')
    return { name, status, text: '失败：' + (s.failure || '原因未知') + ' · ' + stats };
  if (status === 'CANCELLED')
    return { name, status, text: '已取消：' + (s.failure || '原因未知') + ' · ' + stats };
  return { name, status, text: stats + ' · 产出 ' + s.findingCount + ' 条' };
}
export function severityCounts(findings) {
  return SEVERITIES.map((severity) => ({
    severity,
    count: findings.filter((f) => f.severity === severity).length,
  })).filter((c) => c.count > 0);
}

export function formatReviewTime(value) {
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

export function recordPath(kind, { page, size, status, keyword, reviewId, sync }) {
  const params = new URLSearchParams({ page, size, status, keyword: keyword.trim() });
  if (reviewId) params.set('reviewId', reviewId);
  if (sync && kind === 'reviews') params.set('sync', 'true');
  return '/api/admin/' + kind + '?' + params;
}
