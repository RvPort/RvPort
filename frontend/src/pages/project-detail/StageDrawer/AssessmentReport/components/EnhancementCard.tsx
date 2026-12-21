import { Button } from 'antd'

import type { EnhancementSuggestion, ReviewState } from '@/types/project/assessment-review'

import { reviewRisks, suggestionLabels, suggestionStates } from '../reviewPresentation'

import styles from './EnhancementCard.module.scss'

interface Props {
  enhancement: EnhancementSuggestion
  reviewState?: ReviewState
  currentRiskLevel?: string | null
  disabled?: boolean
  onDecision?: (accept: boolean) => void
}

const acceptLabels = {
  KEEP: '采纳保留建议',
  REMOVE: '采纳并排除',
  ADJUST: '采纳调整',
  INSERT: '确认新增'
}

function riskName(value?: string | null) {
  return value ? (reviewRisks[value.toUpperCase()]?.label ?? value) : '未标注'
}

export function EnhancementCard({
  enhancement,
  reviewState,
  currentRiskLevel,
  disabled,
  onDecision
}: Props) {
  const { verdict, state, confidence, adjustment, reason, reasonEn, sourceRefs } = enhancement
  const pending = state === 'PROPOSED'
  const englishReason = reasonEn?.trim() !== reason?.trim() && reasonEn?.trim()
  const englishSuggestion =
    verdict === 'ADJUST' &&
    adjustment?.suggestionEn?.trim() !== adjustment?.suggestion?.trim() &&
    adjustment?.suggestionEn?.trim()
  const refs = [...new Set(sourceRefs.filter(Boolean))]
  return (
    <section className={styles.card} aria-label="AI 建议">
      <div className={styles.meta}>
        <h4>AI {suggestionLabels[verdict]}</h4>
        <span>{suggestionStates[state]}</span>
        {Number.isFinite(confidence) ? (
          <span>置信度 {Number((confidence * 100).toFixed(1))}%</span>
        ) : null}
      </div>
      {reason ? <p>{reason}</p> : null}
      {verdict === 'ADJUST' && adjustment ? (
        <>
          {adjustment.severity ? (
            <p>
              风险等级{' '}
              {state !== 'ACCEPTED' && riskName(currentRiskLevel) !== riskName(adjustment.severity)
                ? riskName(currentRiskLevel) + ' → '
                : ''}
              {riskName(adjustment.severity)}
            </p>
          ) : null}
          {adjustment.actionable != null ? (
            <p>可操作性 {adjustment.actionable ? '可操作' : '不可操作'}</p>
          ) : null}
          {adjustment.blocking != null ? <p>是否阻塞 {adjustment.blocking ? '是' : '否'}</p> : null}
          {adjustment.suggestion ? <p>{adjustment.suggestion}</p> : null}
        </>
      ) : null}
      {englishReason || englishSuggestion ? (
        <details>
          <summary>英文说明</summary>
          {englishReason ? <p lang="en">{englishReason}</p> : null}
          {englishSuggestion ? <p lang="en">{englishSuggestion}</p> : null}
        </details>
      ) : null}
      {refs.length ? (
        <details>
          <summary>证据引用（{refs.length}）</summary>
          {refs.map((ref) => (
            <code key={ref}>{ref}</code>
          ))}
        </details>
      ) : null}
      {pending && onDecision ? (
        <>
          {verdict === 'KEEP' && (
            <small>
              {reviewState === 'EXCLUDED'
                ? '此问题已排除。采纳保留建议不会恢复该问题。'
                : '采纳仅记录保留建议，不改变问题的复核状态。'}
            </small>
          )}
          {verdict === 'REMOVE' && (
            <small>
              {reviewState === 'EXCLUDED'
                ? '此问题已排除。采纳后将用 AI 建议替换当前排除原因。'
                : reviewState === 'TO_FIX'
                  ? '此问题已列为待修复。采纳后将排除该问题，并移出待修复清单。'
                  : '采纳后问题将标记为已排除。'}
            </small>
          )}
          <div className={styles.actions}>
            <Button
              type="primary"
              size="small"
              disabled={disabled}
              onClick={() => onDecision(true)}
            >
              {acceptLabels[verdict]}
            </Button>
            <Button size="small" disabled={disabled} onClick={() => onDecision(false)}>
              不采纳
            </Button>
          </div>
        </>
      ) : null}
    </section>
  )
}
