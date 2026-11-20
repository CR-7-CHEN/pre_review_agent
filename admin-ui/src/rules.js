const normalize = (text) => text.replace(/\r\n/g, '\n');

export function loadRules(rules) {
  return Object.fromEntries(
    rules.map(({ id, content, triggered, discarded }) => {
      const normalized = normalize(content);
      return [
        id,
        {
          rawOriginal: content,
          original: normalized,
          draft: normalized,
          ...(typeof triggered === 'number'
            ? { triggered, discarded: discarded || 0 }
            : {}),
        },
      ];
    }),
  );
}

export function mergeRules(state, rules) {
  const fresh = loadRules(rules);
  for (const [id, existing] of Object.entries(state)) {
    if (existing.draft === existing.original) continue;
    const remote = fresh[id];
    fresh[id] = {
      ...(remote || existing),
      rawOriginal: existing.rawOriginal,
      original: existing.original,
      draft: existing.draft,
      remoteChanged: !remote || remote.rawOriginal !== existing.rawOriginal,
      remoteDeleted: !remote,
    };
  }
  return fresh;
}

export function editRule(state, id, draft) {
  return { ...state, [id]: { ...state[id], draft: normalize(draft) } };
}

export function saveRule(state, { id, content, triggered, discarded }) {
  const normalized = normalize(content);
  const prev = state?.[id];
  return {
    ...state,
    [id]: {
      rawOriginal: content,
      original: normalized,
      draft: normalized,
      ...(typeof triggered === 'number'
        ? { triggered, discarded: discarded || 0 }
        : typeof prev?.triggered === 'number'
          ? { triggered: prev.triggered, discarded: prev.discarded || 0 }
          : {}),
    },
  };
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
  if (entry.remoteChanged) throw new Error('规则已在其他窗口修改或删除，请重新读取。');
  if (!entry.draft.trim()) throw new Error('规则内容不能为空。');
  if (entry.draft.length > 16000)
    throw new Error('每条规则最多 16000 个字符。');
  return {
    content: entry.draft,
    previousContent: entry.rawOriginal ?? entry.original,
  };
}

export function markConflict(conflicts, id, creating = false) {
  if (creating || !id) return conflicts || {};
  return { ...(conflicts || {}), [id]: true };
}

export function clearConflict(conflicts, id) {
  if (!conflicts || !id || !conflicts[id]) return conflicts || {};
  const next = { ...conflicts };
  delete next[id];
  return next;
}

export function clearCleanConflicts(conflicts, mergedRules) {
  if (!conflicts) return {};
  const next = {};
  for (const [id, flagged] of Object.entries(conflicts)) {
    const rule = mergedRules?.[id];
    if (flagged && rule && rule.draft !== rule.original && rule.remoteChanged) {
      next[id] = true;
    }
  }
  return next;
}

export function isConflicted(conflicts, id, creating = false) {
  return !creating && !!id && !!conflicts?.[id];
}
