const PHONE = /^1[3-9]\d{9}$/;
const USERNAME = /^[\p{Script=Han}A-Za-z0-9_]{2,20}$/u;

export function passwordProblem(password, { username = '', phone = '' } = {}) {
  if ([...password].length < 8) return '密码至少 8 个字符。';
  if (new TextEncoder().encode(password).length > 72) return '密码过长，不能超过 72 字节。';
  if (
    (username && password.toLowerCase() === username.toLowerCase()) ||
    (phone && password === phone)
  )
    return '密码不能与用户名或手机号相同。';
  return null;
}

export function usernameProblem(username) {
  const name = (username || '').trim();
  if (!USERNAME.test(name)) return '用户名为 2 到 20 个字符，可用中文、字母、数字和下划线。';
  if (/^\d+$/.test(name)) return '用户名不能是纯数字。';
  return null;
}

export function registerProblem({ type = 'PERSONAL', teamName = '', inviteCode = '', phone, username, password, confirm }) {
  if (type === 'CREATE_TEAM') {
    const length = [...teamName.trim()].length;
    if (length < 2 || length > 30) return '团队名称为 2 到 30 个字符。';
  }
  if (type === 'JOIN_TEAM' && !inviteCode.trim()) return '请填写邀请码。';
  if (!PHONE.test(phone.trim())) return '请填写 11 位手机号。';
  const nameIssue = usernameProblem(username);
  if (nameIssue) return nameIssue;
  const name = username.trim();
  return (
    passwordProblem(password, { username: name, phone: phone.trim() }) ||
    (password === confirm ? null : '两次输入的密码不一致。')
  );
}

export function changePasswordProblem({ current, next, confirm }, username) {
  if (!current) return '请填写当前密码。';
  if (next === current) return '新密码不能与当前密码相同。';
  return (
    passwordProblem(next, { username }) ||
    (next === confirm ? null : '两次输入的新密码不一致。')
  );
}

/** 关闭公开注册后，仍可凭邀请码加入团队。 */
export function registerTypes({ registration, accounts }) {
  if (registration) return ['PERSONAL', 'CREATE_TEAM', 'JOIN_TEAM'];
  return accounts ? ['JOIN_TEAM'] : [];
}

/** 邀请码放在 # 之后，浏览器不会把它发给服务器。 */
export function inviteLink(origin, base, code) {
  return origin + base.replace(/\/+$/, '') + '/login#invite=' + encodeURIComponent(code);
}

export function inviteFromHash(hash) {
  return new URLSearchParams(hash.replace(/^#/, '')).get('invite') || '';
}

export function formatDateTime(value) {
  const date = new Date(value);
  const year = String(date.getFullYear()).padStart(4, '0');
  const [month, day, hour, minute, second] = [
    date.getMonth() + 1,
    date.getDate(),
    date.getHours(),
    date.getMinutes(),
    date.getSeconds(),
  ].map((part) => String(part).padStart(2, '0'));
  return `${year}-${month}-${day} ${hour}:${minute}:${second}`;
}

export function repositoryChangeText(change) {
  if (!change) return '';
  return `${change.username} 于 ${formatDateTime(change.changedAt)} ${change.enabled ? '打开' : '关闭'}`;
}

export function inviteStatusMeta(status) {
  if (status === 'EXPIRED') return { tone: 'muted', text: '已过期' };
  if (status === 'REVOKED') return { tone: 'muted', text: '已撤销' };
  return { tone: 'success', text: '有效中' };
}

export function canCopyInvite(row) {
  return Boolean(row && row.status === 'ACTIVE' && row.copyable);
}

export function invitesPath({ page, size }) {
  const query = new URLSearchParams({ page, size });
  return '/api/admin/team/invites?' + query;
}
