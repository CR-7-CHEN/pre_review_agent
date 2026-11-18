import test from 'node:test';
import assert from 'node:assert/strict';
import {
  loadRules,
  editRule,
  saveRule,
  reloadRule,
  removeRule,
  hasDrafts,
  rulePayload,
} from '../src/rules.js';

test('切换指标与重新读取一条指标时保留其他未保存草稿', () => {
  let state = loadRules([
    { id: 'R1', content: '# 原规则' },
    { id: 'R2', content: '# 密钥' },
  ]);
  state = editRule(state, 'R1', '# 本地改动');
  state = editRule(state, 'R2', '# 本地密钥规则');
  assert.equal(hasDrafts(state), true);
  state = reloadRule(state, { id: 'R1', content: '# 服务端修改' });
  assert.equal(state.R1.draft, '# 服务端修改');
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
