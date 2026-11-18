const SEVERITIES = ['P0', 'P1', 'P2'];
const RULE_NAMES = {
  R1: '补丁式修复',
  R2: '硬编码密钥',
  R3: '改动不聚焦',
  R4: '不遵循风格或重复造轮子',
  R5: '缺少测试',
  R6: '多余功能或注释',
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
export function ruleLabel(rule) {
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
export function severityCounts(findings) {
  return SEVERITIES.map((severity) => ({
    severity,
    count: findings.filter((f) => f.severity === severity).length,
  })).filter((c) => c.count > 0);
}
export function noteText(record) {
  if (record.failure) return record.failure;
  if (record.status !== 'SUCCESS') return '查看详情';
  return record.findingCount
    ? record.findingCount + ' 条意见'
    : '未发现不符合项';
}
