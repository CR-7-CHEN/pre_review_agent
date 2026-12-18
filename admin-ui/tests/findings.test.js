import test from 'node:test';
import assert from 'node:assert/strict';
import {
  location,
  prStateLabel,
  ruleLabel,
  severityCounts,
  sortFindings,
} from '../src/findings.js';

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

test('规则编号附带中文名称，未知编号原样显示', () => {
  assert.equal(ruleLabel('R2'), 'R2 硬编码密钥');
  assert.equal(ruleLabel('R9'), 'R9');
});

test('PR 关闭状态文案映射：CLOSED 显示 PR已关闭，其余显示 PR未关闭', () => {
  assert.equal(prStateLabel('OPEN'), 'PR未关闭');
  assert.equal(prStateLabel('CLOSED'), 'PR已关闭');
  assert.equal(prStateLabel(undefined), 'PR未关闭');
});
