import test from 'node:test';
import assert from 'node:assert/strict';
import { darkColors, lightColors } from '../src/theme.js';

function luminance(hex) {
  const [r, g, b] = hex
    .slice(1)
    .match(/../g)
    .map((x) => parseInt(x, 16) / 255)
    .map((x) => (x <= 0.04045 ? x / 12.92 : ((x + 0.055) / 1.055) ** 2.4));
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

const ratio = (a, b) =>
  (Math.max(luminance(a), luminance(b)) + 0.05) /
  (Math.min(luminance(a), luminance(b)) + 0.05);

for (const [name, colors] of [
  ['浅色主题', lightColors],
  ['深色主题', darkColors],
]) {
  test(`${name}：正文、弹窗、输入框、辅助文字、操作与状态均满足 AC-25`, () => {
    for (const bg of ['page', 'surface', 'field', 'elevated']) {
      assert.ok(ratio(colors.text, colors[bg]) >= 7, `${name}:${bg}:正文`);
      for (const fg of ['muted', 'accent', 'success', 'warning', 'danger'])
        assert.ok(ratio(colors[fg], colors[bg]) >= 4.5, `${name}:${bg}:${fg}`);
    }
    for (const bg of ['accent', 'accentHover', 'accentActive'])
      assert.ok(ratio(colors.onAccent, colors[bg]) >= 4.5, `${name}:${bg}:主按钮`);
  });
}
