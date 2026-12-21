import type { ThemeConfig } from 'antd'
import type { CSSProperties } from 'react'

export const WORKFLOW_DRAWER_WIDTHS = {
  standard: 'min(100vw, 1040px)',
  wide: 'min(100vw, 1440px)'
} as const

export const DRAWER_WIDTH = WORKFLOW_DRAWER_WIDTHS.standard

const themeToken = {
  colorPrimary: '#1F70EA',
  colorBorder: 'rgba(224, 224, 224, 0.9333)',
  borderRadius: 2
} as const

export const workflowPalette = {
  primary: '#245BFF',
  link: '#194EDC',
  line: '#5879B5',
  lane: '#EDF2FF',
  laneBorder: '#D6E4FF',
  completed: '#FBFCFE',
  completedBorder: '#DBE3EE',
  completedIconSurface: '#DFF3E9',
  completedText: '#175940',
  running: '#E7F5FA',
  runningBorder: '#91D6E4',
  runningText: '#006B78',
  runningSignal: '#00A6BA'
} as const

export const workflowPaletteStyle = {
  '--workflow-primary': workflowPalette.primary,
  '--workflow-muted': '#566378',
  '--workflow-error': '#a3331d',
  '--workflow-error-surface': '#ffede8',
  '--workflow-tooltip': '#283448',
  '--workflow-lane': workflowPalette.lane,
  '--workflow-lane-border': workflowPalette.laneBorder,
  '--workflow-completed': workflowPalette.completed,
  '--workflow-completed-border': workflowPalette.completedBorder,
  '--workflow-completed-icon-surface': workflowPalette.completedIconSurface,
  '--workflow-completed-text': workflowPalette.completedText,
  '--workflow-running': workflowPalette.running,
  '--workflow-running-border': workflowPalette.runningBorder,
  '--workflow-running-text': workflowPalette.runningText,
  '--workflow-running-signal': workflowPalette.runningSignal
} as CSSProperties

export const workflowStageTheme: ThemeConfig = {
  token: { colorPrimary: workflowPalette.primary, colorLink: workflowPalette.link }
}

export const antdTheme: ThemeConfig = {
  cssVar: { prefix: 'ant' },
  token: {
    colorPrimary: themeToken.colorPrimary,
    colorLink: '#1761C9',
    colorLinkHover: '#1658B5',
    colorLinkActive: '#124A98',
    colorBorder: themeToken.colorBorder,
    borderRadius: themeToken.borderRadius,
    borderRadiusLG: 12,
    borderRadiusSM: 4,
    motionDurationFast: '0.1s',
    motionDurationMid: '0.2s',
    motionDurationSlow: '0.3s',
    // See STYLE_GUIDE.md. Page / panel / section headings use h3 / h4 / h5 tokens.
    fontSize: 14,
    fontSizeSM: 12,
    lineHeight: 22 / 14,
    lineHeightSM: 20 / 12,
    fontSizeHeading1: 32,
    fontSizeHeading2: 24,
    fontSizeHeading3: 20,
    fontSizeHeading4: 18,
    fontSizeHeading5: 16,
    lineHeightHeading1: 40 / 32,
    lineHeightHeading2: 32 / 24,
    lineHeightHeading3: 28 / 20,
    lineHeightHeading4: 24 / 18,
    lineHeightHeading5: 24 / 16,
    fontWeightStrong: 600
  },
  components: {
    Button: {
      fontWeight: 400,
      defaultShadow: 'none',
      primaryShadow: 'none',
      dangerShadow: 'none'
    },
    Card: {
      headerFontSize: 16,
      headerHeight: 48,
      fontWeightStrong: 500
    },
    Form: {
      verticalLabelPadding: '0 0 4px',
      labelFontSize: 12,
      labelColor: '#666666'
    },
    Table: {
      headerBg: '#EDF4FF',
      borderColor: '#E0E0E0',
      headerSplitColor: '#E0E0E0'
    }
  }
}

export const taskHistoryTheme: ThemeConfig = {
  components: {
    Pagination: { itemSizeSM: 20, fontSize: 12, fontSizeIcon: 10 }
  }
}
