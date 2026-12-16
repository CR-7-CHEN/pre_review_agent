export const lightColors = {
  page: '#f5f7fa',
  surface: '#ffffff',
  elevated: '#f0f4f8',
  field: '#ffffff',
  border: '#d0d7de',
  borderSubtle: '#e5e9ef',
  text: '#111827',
  muted: '#4b5563',
  accent: '#1d4ed8',
  onAccent: '#ffffff',
  accentHover: '#1e40af',
  accentActive: '#1e3a8a',
  success: '#116329',
  warning: '#9a4d00',
  danger: '#b91c1c',
};

export const darkColors = {
  page: '#0d1117',
  surface: '#161b22',
  elevated: '#1c2128',
  field: '#0d1117',
  border: '#30363d',
  borderSubtle: '#21262d',
  text: '#e6edf3',
  muted: '#9198a1',
  accent: '#58a6ff',
  onAccent: '#0d1117',
  accentHover: '#79c0ff',
  accentActive: '#388bfd',
  success: '#3fb950',
  warning: '#d29922',
  danger: '#ff7b72',
};

export const colors = lightColors;

export function createTokens(mode = 'light') {
  const c = mode === 'dark' ? darkColors : lightColors;
  return {
    colorBgBase: c.page,
    colorBgLayout: c.page,
    colorBgContainer: c.surface,
    colorBgElevated: c.elevated,
    colorBorder: c.border,
    colorBorderSecondary: c.borderSubtle,
    colorText: c.text,
    colorTextHeading: c.text,
    colorTextSecondary: c.muted,
    colorTextTertiary: c.muted,
    colorTextQuaternary: c.muted,
    colorTextDisabled: c.muted,
    colorTextPlaceholder: c.muted,
    colorTextLightSolid: c.onAccent,
    colorPrimary: c.accent,
    colorPrimaryHover: c.accentHover,
    colorPrimaryActive: c.accentActive,
    colorLink: c.accent,
    colorInfo: c.accent,
    colorSuccess: c.success,
    colorWarning: c.warning,
    colorError: c.danger,
    borderRadius: 8,
    controlHeight: 38,
    fontFamily:
      '"Inter", "Segoe UI", "PingFang SC", "Microsoft YaHei UI", sans-serif',
  };
}

export const tokens = createTokens('light');
