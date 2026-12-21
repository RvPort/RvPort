import type { CSSProperties } from 'react'

// 用同一组数值驱动原生编辑器选项和 CSS，避免虚拟滚动按另一套行高计算。
export const codeMetrics = {
  fontFamily:
    'SFMono-Regular, Menlo, Consolas, "Liberation Mono", "Noto Sans Mono CJK SC", monospace',
  fontSize: 14,
  lineHeight: 22,
  tabSize: 4
} as const

export const codeStyle = {
  '--rv-code-font': codeMetrics.fontFamily,
  '--rv-code-size': `${codeMetrics.fontSize}px`,
  '--rv-code-line': `${codeMetrics.lineHeight}px`,
  '--rv-code-tab': codeMetrics.tabSize,
  '--rv-code-text': '#24292f',
  '--rv-code-muted': '#57606a',
  '--rv-code-surface': '#fff',
  '--rv-code-subtle': '#f7f8fa',
  '--rv-code-hover': '#edf4ff',
  '--rv-code-active': '#daeaff',
  '--rv-code-accent': '#1761c9',
  '--rv-code-focus': '#1761c9',
  '--rv-code-added': '#dafbe1',
  '--rv-code-removed': '#ffebe9',
  '--rv-code-border': '#e6e9ee',
  '--rv-code-highlight': '#fffbe6',
  '--rv-code-mark': '#fff1b8',
  '--rv-code-marker': '#faad14',
  '--rv-code-error': '#b42318',
  '--rv-code-gap': '8px',
  '--rv-code-inset': '12px',
  '--rv-code-radius': '6px'
} as CSSProperties
