import { useState } from 'react'
import { CheckOutlined, StopOutlined, UndoOutlined } from '@ant-design/icons'
import { Button, Input } from 'antd'

import BaseModal from '@/components/BaseModal'
import type { ReviewState } from '@/types/project/assessment-review'

import type { ReviewAction } from '../useAssessmentReviewActions'
import ReviewSubmissionFeedback from './ReviewSubmissionFeedback'

import styles from './AssessmentReviewBrowser.module.scss'

export default function ReviewDecisionControls({
  ids,
  disabled,
  pending,
  submit,
  batch = false,
  state,
  restoreState
}: {
  ids: string[]
  disabled: boolean
  pending: boolean
  submit: (ids: string[], action: ReviewAction, reason?: string) => Promise<boolean>
  batch?: boolean
  state?: ReviewState
  restoreState?: ReviewState | null
}) {
  const [scope, setScope] = useState<string>()
  const selection = JSON.stringify(ids)
  const excluding = scope === selection
  const [reason, setReason] = useState('')
  const [invalid, setInvalid] = useState(false)
  const [failed, setFailed] = useState(false)
  const unavailable = disabled || !ids.length || (!batch && pending)
  const excluded = state === 'EXCLUDED'
  const restoresToFix = excluded && restoreState === 'TO_FIX'
  const showInclude = batch || (state !== 'TO_FIX' && !restoresToFix)
  const restoreLabel = batch ? '恢复' : restoresToFix ? '恢复为待修复' : '恢复为待复核'
  const startExcluding = () => {
    setScope(selection)
    setInvalid(false)
  }
  const restore = () => void submit(ids, 'RESTORE')
  const close = () => {
    setScope(undefined)
    setReason('')
    setInvalid(false)
    setFailed(false)
  }
  if (scope !== undefined && !excluding) close()
  return (
    <>
      <div
        className={styles.decisionControls}
        role="group"
        aria-label={batch ? '批量复核操作' : '当前问题复核操作'}
      >
        {showInclude && (
          <Button
            size="small"
            type="primary"
            icon={<CheckOutlined aria-hidden />}
            aria-label={batch ? '批量设为待修复' : undefined}
            disabled={unavailable}
            loading={pending}
            onClick={() => void submit(ids, 'INCLUDE')}
          >
            设为待修复
          </Button>
        )}
        <Button
          size="small"
          disabled={unavailable}
          autoInsertSpace={false}
          icon={<StopOutlined aria-hidden />}
          aria-label={batch ? '批量排除' : undefined}
          onClick={startExcluding}
        >
          {excluded ? '修改排除原因' : '排除'}
        </Button>
        {batch || excluded ? (
          <Button
            size="small"
            disabled={unavailable}
            autoInsertSpace={false}
            icon={<UndoOutlined aria-hidden />}
            aria-label={batch ? '批量恢复' : undefined}
            onClick={restore}
          >
            {restoreLabel}
          </Button>
        ) : null}
      </div>
      <BaseModal
        visible={excluding}
        title={batch ? `批量排除 ${ids.length} 项问题` : '排除问题'}
        busy={pending}
        onCancel={close}
        okText="确认排除"
        cancelText="取消"
        confirmLoading={pending}
        okButtonProps={{ disabled: unavailable || !excluding }}
        onOk={async () => {
          if (!excluding || unavailable) return
          if (!reason.trim() || reason.trim().length > 4000) {
            setInvalid(true)
            return
          }
          if (await submit(ids, 'EXCLUDE', reason)) close()
          else setFailed(true)
        }}
      >
        <ReviewSubmissionFeedback failed={failed} onSaved={close} />
        <label htmlFor={batch ? 'batch-exclusion-reason' : 'item-exclusion-reason'}>排除原因</label>
        <Input.TextArea
          disabled={disabled || pending}
          id={batch ? 'batch-exclusion-reason' : 'item-exclusion-reason'}
          value={reason}
          onChange={(event) => setReason(event.target.value)}
          rows={4}
          maxLength={4000}
          showCount
          status={invalid ? 'error' : undefined}
          aria-invalid={invalid}
        />
        {invalid ? <p role="alert">请填写排除原因（最多 4000 字）。</p> : null}
        {batch ? <p>所选问题使用同一排除原因；恢复时回到各自排除前的状态。</p> : null}
      </BaseModal>
    </>
  )
}
