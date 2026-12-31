export default {
  content: {
    relative: true,
    files: ['./index.html', './src/**/*.{vue,js,ts,jsx,tsx}'],
  },
  // 两套入口共享样式入口，全局重置仍由现有 base.css 负责。
  corePlugins: { preflight: false },
  theme: {
    extend: {
      colors: {
        canvas: 'var(--za-bg-canvas)',
        surface: 'var(--za-bg-surface)',
        subtle: 'var(--za-bg-subtle)',
        hover: 'var(--za-bg-hover)',
        ink: {
          DEFAULT: 'var(--za-ink-primary)',
          secondary: 'var(--za-ink-secondary)',
          muted: 'var(--za-ink-muted)',
          inverse: 'var(--za-ink-inverse)',
        },
        accent: {
          DEFAULT: 'var(--za-accent)',
          hover: 'var(--za-accent-hover)',
          soft: 'var(--za-accent-soft)',
        },
        'status-ok': {
          fg: 'var(--za-status-ok-fg)',
          bg: 'var(--za-status-ok-bg)',
        },
        'status-warn': {
          fg: 'var(--za-status-warn-fg)',
          bg: 'var(--za-status-warn-bg)',
          border: 'var(--za-status-warn-border)',
        },
        'status-danger': {
          fg: 'var(--za-status-danger-fg)',
          bg: 'var(--za-status-danger-bg)',
          border: 'var(--za-status-danger-border)',
        },
        mark: 'var(--za-mark-bg)',
        hairline: 'var(--za-border-hairline)',
        strong: 'var(--za-border-strong)',
      },
      borderColor: { default: 'var(--za-border-hairline)' },
      fontFamily: {
        sans: ['var(--za-font-sans)'],
        mono: ['var(--za-font-mono)'],
      },
      maxWidth: { za: 'var(--za-max-width)' },
      borderRadius: {
        'za-xs': 'var(--za-radius-xs)',
        'za-sm': 'var(--za-radius-sm)',
        'za-md': 'var(--za-radius-md)',
        'za-lg': 'var(--za-radius-lg)',
        'za-pill': 'var(--za-radius-pill)',
      },
      boxShadow: {
        card: 'var(--za-shadow-card)',
        popover: 'var(--za-shadow-popover)',
      },
      transitionTimingFunction: {
        za: 'var(--za-ease)',
        'za-exit': 'var(--za-ease-exit)',
      },
      transitionDuration: {
        'za-fast': 'var(--za-duration-fast)',
        'za-exit': 'var(--za-duration-exit)',
        za: 'var(--za-duration)',
      },
    },
  },
}
