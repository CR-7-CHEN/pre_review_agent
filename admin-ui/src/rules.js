export function loadRules(rules) {
  return Object.fromEntries(
    rules.map(({ id, content }) => [id, { original: content, draft: content }]),
  );
}

export function editRule(state, id, draft) {
  return { ...state, [id]: { ...state[id], draft } };
}

export function saveRule(state, { id, content }) {
  return { ...state, [id]: { original: content, draft: content } };
}

export const reloadRule = saveRule;

export function removeRule(state, id) {
  return Object.fromEntries(
    Object.entries(state).filter(([key]) => key !== id),
  );
}

export function hasDrafts(state) {
  return Object.values(state).some(({ original, draft }) => original !== draft);
}

export function rulePayload(state, id) {
  const entry = state[id];
  if (!entry.draft.trim()) throw new Error('规则内容不能为空。');
  if (entry.draft.length > 16000)
    throw new Error('每条规则最多 16000 个字符。');
  return { content: entry.draft, previousContent: entry.original };
}
