import { type ReactNode, useCallback, useRef, useState } from 'react'
import { Link } from 'react-router'

import { WORKFLOW_DRAWER_WIDTHS } from '@/theme'

import { projectAssessmentPath } from '../../projectView'
import RecordViewTitle from '../components/RecordViewTitle'
import StageSurface from '../components/StageSurface'
import type { StageDrawerProps } from '../types'
import AssessmentWorkspace from './components/AssessmentWorkspace'
import { AssessmentReportTitle } from './components/drawer-chrome'
import HistoricalAssessmentReport from './components/HistoricalAssessmentReport'
import ReportHistory from './components/ReportHistory'

export default function Report({
  projectId,
  assessmentReportId,
  regenerateAssessment,
  visible,
  presentation,
  onClose,
  onStageChange
}: StageDrawerProps) {
  const [view, setView] = useState<'current' | 'history' | 'record'>(
    assessmentReportId ? 'record' : 'current'
  )
  const [recordId, setRecordId] = useState(assessmentReportId)
  const [isClosing, setIsClosing] = useState(false)
  const [reviewConfirmed, setReviewConfirmed] = useState(false)
  const [hasVisibleReport, setHasVisibleReport] = useState(false)
  const [workspaceFooter, setWorkspaceFooter] = useState<ReactNode>()
  const refreshWorkspace = useRef<(() => void) | null>(null)
  const openManualRepair = useCallback(() => onStageChange?.('manual'), [onStageChange])
  const openSource = useCallback(() => onStageChange?.('assets'), [onStageChange])
  const openKnowledgeBase = useCallback(() => onStageChange?.('kb'), [onStageChange])
  const current = view === 'current'
  const drawerWidth =
    view === 'record' || (current && hasVisibleReport)
      ? WORKFLOW_DRAWER_WIDTHS.wide
      : WORKFLOW_DRAWER_WIDTHS.standard
  const title =
    view === 'history' ? (
      <RecordViewTitle
        backLabel="返回当前概览"
        title="评估报告记录"
        onBack={() => setView('current')}
      />
    ) : view === 'record' ? (
      <RecordViewTitle
        backLabel="返回历史记录"
        title="历史评估报告"
        onBack={() => setView('history')}
      />
    ) : (
      <AssessmentReportTitle />
    )
  return (
    <StageSurface
      visible={visible}
      size={drawerWidth}
      title={title}
      onHistory={current ? () => setView('history') : undefined}
      refresh={
        current ? { label: '刷新结果评估', onClick: () => refreshWorkspace.current?.() } : undefined
      }
      extra={
        assessmentReportId && projectId ? (
          <Link to={projectAssessmentPath(projectId)}>查看当前评估</Link>
        ) : undefined
      }
      panelTitleVisible={!current}
      panelScrollKey={`${view}:${recordId ?? ''}`}
      afterOpenChange={(open) => {
        if (!open) {
          setIsClosing(false)
          setView('current')
          setRecordId(undefined)
        }
      }}
      onClose={() => {
        setIsClosing(true)
        onClose()
      }}
      footer={current ? workspaceFooter : undefined}
    >
      {current ? (
        <AssessmentWorkspace
          projectId={projectId ?? ''}
          live={visible && !isClosing}
          regenerateOnOpen={regenerateAssessment}
          onConfirmedChange={setReviewConfirmed}
          onReportVisibleChange={setHasVisibleReport}
          onFooterChange={setWorkspaceFooter}
          onOpenSource={onStageChange ? openSource : undefined}
          onOpenKnowledgeBase={onStageChange ? openKnowledgeBase : undefined}
          refreshRef={refreshWorkspace}
          onManualRepair={
            presentation !== 'panel' && reviewConfirmed ? openManualRepair : undefined
          }
        />
      ) : (
        <>
          <div hidden={view !== 'history'}>
            <ReportHistory
              projectId={projectId ?? ''}
              onOpen={(id) => {
                setRecordId(id)
                setView('record')
              }}
            />
          </div>
          {view === 'record' && recordId ? (
            <HistoricalAssessmentReport
              key={recordId}
              reportId={recordId}
              projectId={projectId}
              active={visible && !isClosing}
            />
          ) : null}
        </>
      )}
    </StageSurface>
  )
}
