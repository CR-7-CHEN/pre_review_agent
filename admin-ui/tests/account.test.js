import test from 'node:test';
import assert from 'node:assert/strict';
import {
  canCopyInvite,
  changePasswordProblem,
  formatDateTime,
  inviteFromHash,
  inviteLink,
  inviteStatusMeta,
  invitesPath,
  passwordProblem,
  registerProblem,
  registerTypes,
  repositoryChangeText,
} from '../src/account.js';

const valid = { phone: '13812345678', username: '张三_a1', password: 'password-1', confirm: 'password-1' };

test('valid registration passes and surrounding spaces are ignored', () => {
  assert.equal(registerProblem(valid), null);
  assert.equal(registerProblem({ ...valid, phone: ' 13812345678 ', username: ' 张三 ' }), null);
});

test('phone must be an 11 digit mainland number', () => {
  for (const phone of ['1381234567', '138123456789', '1381234567a', '12812345678', '１３８１２３４５６７８', ''])
    assert.match(registerProblem({ ...valid, phone }), /手机号/);
});

test('username rules match the server', () => {
  for (const username of ['a', 'a'.repeat(21), 'a b', 'a@b'])
    assert.match(registerProblem({ ...valid, username }), /用户名/);
  assert.match(registerProblem({ ...valid, username: '12345' }), /纯数字/);
});

test('password length, bytes, similarity and confirmation are checked', () => {
  assert.match(passwordProblem('1234567'), /8 个字符/);
  assert.match(passwordProblem('密'.repeat(25)), /72 字节/);
  assert.equal(passwordProblem('密'.repeat(24)), null);
  assert.match(registerProblem({ ...valid, username: 'Same_name', password: 'same_NAME', confirm: 'same_NAME' }), /相同/);
  assert.match(registerProblem({ ...valid, password: valid.phone, confirm: valid.phone }), /相同/);
  assert.match(registerProblem({ ...valid, confirm: 'other-pass' }), /不一致/);
});

test('changing a password needs the current one and a different new one', () => {
  assert.match(changePasswordProblem({ current: '', next: 'password-2', confirm: 'password-2' }), /当前密码/);
  assert.match(changePasswordProblem({ current: 'password-2', next: 'password-2', confirm: 'password-2' }), /不能与当前/);
  assert.equal(changePasswordProblem({ current: 'password-1', next: 'password-2', confirm: 'password-2' }, 'user'), null);
});

test('team registration needs a team name or an invite code', () => {
  for (const teamName of ['', '一', 'x'.repeat(31)])
    assert.match(registerProblem({ ...valid, type: 'CREATE_TEAM', teamName }), /团队名称/);
  assert.equal(registerProblem({ ...valid, type: 'CREATE_TEAM', teamName: ' 研发 ' }), null);
  assert.match(registerProblem({ ...valid, type: 'JOIN_TEAM', inviteCode: ' ' }), /邀请码/);
  assert.equal(registerProblem({ ...valid, type: 'JOIN_TEAM', inviteCode: 'ABCD' }), null);
});

test('closing registration still leaves joining by invite', () => {
  assert.deepEqual(registerTypes({ registration: true, accounts: true }), ['PERSONAL', 'CREATE_TEAM', 'JOIN_TEAM']);
  assert.deepEqual(registerTypes({ registration: false, accounts: true }), ['JOIN_TEAM']);
  assert.deepEqual(registerTypes({}), []);
});

test('invite links keep the code out of the request and work under a sub path', () => {
  const link = inviteLink('https://review.example', '/pr/', 'ABCD-EFGH');
  assert.equal(link, 'https://review.example/pr/login#invite=ABCD-EFGH');
  assert.equal(inviteLink('https://review.example', '/', 'A'), 'https://review.example/login#invite=A');
  assert.equal(inviteFromHash(new URL(link).hash), 'ABCD-EFGH');
  assert.equal(inviteFromHash(''), '');
});

test('formatDateTime formats as yyyy-MM-dd HH:mm:ss', () => {
  const sample = new Date(2026, 0, 5, 8, 9, 4).getTime();
  assert.equal(formatDateTime(sample), '2026-01-05 08:09:04');
});

test('repository change text names the person and the direction', () => {
  assert.equal(repositoryChangeText(undefined), '');
  assert.match(repositoryChangeText({ username: '张三', enabled: true, changedAt: 0 }), /^张三 于 \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} 打开$/);
  assert.match(repositoryChangeText({ username: '李四', enabled: false, changedAt: 0 }), /关闭$/);
});

test('inviteStatusMeta maps all invite record states', () => {
  assert.deepEqual(inviteStatusMeta('ACTIVE'), { tone: 'success', text: '有效中' });
  assert.deepEqual(inviteStatusMeta('EXPIRED'), { tone: 'muted', text: '已过期' });
  assert.deepEqual(inviteStatusMeta('REVOKED'), { tone: 'muted', text: '已撤销' });
});

test('canCopyInvite allows only active copyable invites', () => {
  assert.equal(canCopyInvite({ status: 'ACTIVE', copyable: true }), true);
  assert.equal(canCopyInvite({ status: 'ACTIVE', copyable: false }), false);
  assert.equal(canCopyInvite({ status: 'EXPIRED', copyable: true }), false);
  assert.equal(canCopyInvite({ status: 'REVOKED', copyable: false }), false);
});

test('invitesPath builds server pagination query', () => {
  assert.equal(invitesPath({ page: 2, size: 10 }), '/api/admin/team/invites?page=2&size=10');
});
