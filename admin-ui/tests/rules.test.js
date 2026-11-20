import test from 'node:test';
import assert from 'node:assert/strict';
import {
  clearCleanConflicts,
  clearConflict,
  editRule,
  hasDrafts,
  isConflicted,
  loadRules,
  markConflict,
  mergeRules,
  reloadRule,
  removeRule,
  rulePayload,
  saveRule,
} from '../src/rules.js';

test('刷新时保留草稿原始版本，发现其他窗口修改后不能覆盖远端', () => {
  let state = loadRules([{ id: 'R1', content: '# 原版' }, { id: 'R2', content: '# 密钥' }]);
  state = editRule(state, 'R1', '# 本地草稿');
  state = mergeRules(state, [{ id: 'R1', content: '# 远端已改' }, { id: 'R2', content: '# 密钥新' }]);
  assert.equal(state.R1.draft, '# 本地草稿');
  assert.equal(state.R1.original, '# 原版');
  assert.equal(state.R1.remoteChanged, true);
  assert.equal(state.R1.remoteDeleted, false);
  assert.throws(() => rulePayload(state, 'R1'), /其他窗口/);
  assert.equal(state.R2.original, '# 密钥新');
});

test('远端已删除的规则在刷新后仍能取回草稿，且清理无草稿规则的残留冲突', () => {
  let state = loadRules([{ id: 'R1', content: '# 原版' }, { id: 'R2', content: '# 干净规则' }]);
  state = editRule(state, 'R1', '# 本地草稿');
  let conflicts = markConflict(markConflict({}, 'R1'), 'R2');
  state = mergeRules(state, [{ id: 'R2', content: '# 远端已更新' }]);
  conflicts = clearCleanConflicts(conflicts, state);
  assert.equal(state.R1.draft, '# 本地草稿');
  assert.equal(state.R1.remoteChanged, true);
  assert.equal(state.R1.remoteDeleted, true);
  assert.equal(isConflicted(conflicts, 'R1'), true);
  assert.equal(isConflicted(conflicts, 'R2'), false);
});

test('切换指标与重新读取一条指标时保留其他未保存草稿', () => {
  let state = loadRules([
    { id: 'R1', content: '# 原规则', triggered: 3, discarded: 1 },
    { id: 'R2', content: '# 密钥' },
  ]);
  state = editRule(state, 'R1', '# 本地改动');
  state = editRule(state, 'R2', '# 本地密钥规则');
  assert.equal(hasDrafts(state), true);
  state = reloadRule(state, { id: 'R1', content: '# 服务端修改' });
  assert.equal(state.R1.draft, '# 服务端修改');
  assert.equal(state.R1.triggered, 3);
  assert.equal(state.R2.draft, '# 本地密钥规则');
  assert.deepEqual(rulePayload(state, 'R2'), {
    content: '# 本地密钥规则',
    previousContent: '# 密钥',
  });
});

test('支持服务器分配的新编号和删除全部指标，不重排或复用编号', () => {
  let state = loadRules([{ id: 'R1', content: '# 内置' }]);
  state = saveRule(state, { id: 'R17', content: '# 新指标' });
  state = removeRule(state, 'R1');
  assert.deepEqual(Object.keys(state), ['R17']);
  state = removeRule(state, 'R17');
  assert.deepEqual(state, {});
  assert.equal(hasDrafts(state), false);
});

test('保存仅更新成功指标的基线并使用完整旧 Markdown 检测冲突', () => {
  let state = loadRules([{ id: 'R1', content: '# 原规则\n\n描述\n' }]);
  state = editRule(state, 'R1', '# 修改\n\n新描述\n');
  assert.deepEqual(rulePayload(state, 'R1'), {
    content: '# 修改\n\n新描述\n',
    previousContent: '# 原规则\n\n描述\n',
  });
  assert.throws(
    () => rulePayload(editRule(state, 'R1', ' \n\t'), 'R1'),
    /不能为空/,
  );
  assert.throws(
    () => rulePayload(editRule(state, 'R1', '😀'.repeat(8001)), 'R1'),
    /16000/,
  );
  assert.equal(
    rulePayload(editRule(state, 'R1', '😀'.repeat(8000)), 'R1').content.length,
    16000,
  );
  state = saveRule(state, { id: 'R1', content: '# 修改\n\n新描述\n' });
  assert.equal(hasDrafts(state), false);
  assert.equal(state.R1.original, '# 修改\n\n新描述\n');
});

test('CRLF 规则读取后编辑再撤回不残留假草稿，且冲突状态按规则独立追踪', () => {
  let state = loadRules([{ id: 'R1', content: '# 原规则\r\n\r\n正文\r\n' }]);
  assert.equal(hasDrafts(state), false);
  state = editRule(state, 'R1', '# 原规则\n\n正文\n修改');
  assert.equal(hasDrafts(state), true);
  assert.equal(rulePayload(state, 'R1').previousContent, '# 原规则\r\n\r\n正文\r\n');
  state = editRule(state, 'R1', '# 原规则\n\n正文\n');
  assert.equal(hasDrafts(state), false);

  let conflicts = markConflict({}, 'R1');
  assert.equal(isConflicted(conflicts, 'R1'), true);
  assert.equal(isConflicted(conflicts, 'R2'), false);
  conflicts = clearConflict(conflicts, 'R1');
  assert.equal(isConflicted(conflicts, 'R1'), false);
});
