import { type CSSProperties, type ReactNode, useContext } from 'react'
import { Button, Flex } from 'antd'

import BaseDrawer, { type BaseDrawerProps } from '@/components/BaseDrawer'
import TableViewStateProvider from '@/components/BaseTable/TableViewStateProvider'

import { StageDrawerWidthContext } from '../drawerWidth'
import StagePanel from './StagePanel'
import { StagePresentationContext } from './StagePresentationContext'
import StageRefreshButton, { type StageRefreshAction } from './StageRefreshButton'

import layoutStyles from './StageSurface.module.scss'

export default function StageSurface({
  afterOpenChange,
  children,
  formColumn = false,
  extra,
  footer,
  onHistory,
  historyLabel = '查看历史记录',
  refresh,
  loading,
  panelScrollKey,
  panelTitleVisible = false,
  listStateScope = 'owned',
  styles,
  title,
  visible,
  ...drawerProps
}: BaseDrawerProps & {
  children?: ReactNode
  formColumn?: boolean
  listStateScope?: 'owned' | 'external'
  panelTitleVisible?: boolean
  panelScrollKey?: string
  onHistory?: () => void
  historyLabel?: string
  refresh?: StageRefreshAction
}) {
  const presentation = useContext(StagePresentationContext)
  const content =
    formColumn && presentation !== 'panel' ? (
      <div className={layoutStyles.formColumn}>{children}</div>
    ) : (
      children
    )
  const actions =
    onHistory || refresh ? (
      <Flex align="center" gap={4}>
        {onHistory ? (
          <Button type="link" onClick={onHistory}>
            {historyLabel}
          </Button>
        ) : null}
        {extra}
        {refresh ? <StageRefreshButton {...refresh} /> : null}
      </Flex>
    ) : (
      extra
    )
  const width = useContext(StageDrawerWidthContext)
  // Complete detail content scrolls here; code/log viewers own their bounded inner viewport.
  const bodyStyle: CSSProperties = {
    flex: 1,
    maxWidth: '100%',
    minWidth: 0,
    minHeight: 0,
    padding: presentation === 'panel' ? '8px 12px' : '16px 24px',
    overscrollBehavior: 'contain',
    overflowX: 'hidden',
    overflowY: 'auto'
  }
  const resolvedStyles = typeof styles === 'function' ? undefined : styles
  const resolveSurfaceStyles = (slots: typeof resolvedStyles) => ({
    ...slots,
    body: {
      ...bodyStyle,
      ...slots?.body
    },
    // Keep the drawer's slide animation without animating layout during a viewport resize.
    wrapper: { transitionProperty: 'transform', ...slots?.wrapper }
  })
  const surfaceStyles = resolveSurfaceStyles(resolvedStyles)

  const wrap = (content: ReactNode) =>
    listStateScope === 'external' ? (
      content
    ) : (
      <TableViewStateProvider active={visible}>{content}</TableViewStateProvider>
    )
  if (presentation === 'panel') {
    return wrap(
      <StagePanel
        extra={panelTitleVisible || onHistory || refresh ? actions : undefined}
        footer={footer}
        loading={Boolean(loading)}
        scrollKey={panelScrollKey}
        showTitle={panelTitleVisible}
        styles={surfaceStyles}
        title={title}
        visible={visible}
        onVisibleChange={afterOpenChange}
      >
        {content}
      </StagePanel>
    )
  }

  return wrap(
    <BaseDrawer
      {...drawerProps}
      size={drawerProps.size ?? width}
      afterOpenChange={afterOpenChange}
      extra={actions}
      footer={
        formColumn && footer != null ? (
          <div className={`${layoutStyles.formColumn} ${layoutStyles.formFooter}`}>{footer}</div>
        ) : (
          footer
        )
      }
      loading={loading}
      styles={
        typeof styles === 'function' ? (info) => resolveSurfaceStyles(styles(info)) : surfaceStyles
      }
      title={title}
      visible={visible}
    >
      {content}
    </BaseDrawer>
  )
}
