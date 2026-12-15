import { Button } from 'antd'

import type { EnhancementSuggestion } from '@/types/project/assessment-review'

import styles from './EnhancementCard.module.scss'

interface Props {
  enhancement: EnhancementSuggestion
  currentRiskLevel?: string | null
  onAccept: () => void
  onOverturn: () => void
}

const VERDICT_LABEL: Record<EnhancementSuggestion['verdict'], string> = {
  KEEP: 'KEEP',
  REMOVE: 'REMOVE',
  ADJUST: 'ADJUST',
  INSERT: 'INSERT'
}

/** AI 增强建议卡：verdict 徽标 + 置信度 + 双语理由 + 证据引用 + 处置动作（仅 PROPOSED）。 */
export function EnhancementCard({ enhancement, currentRiskLevel, onAccept, onOverturn }: Props) {
  const decided = enhancement.state !== 'PROPOSED'
  return (
    <section className={`${styles.card} ${styles[enhancement.verdict.toLowerCase()]}`} aria-label="AI 增强建议">
      <h4>AI 增强建议</h4>
      <div className={styles.meta}>
        <span className={styles.badge}>{VERDICT_LABEL[enhancement.verdict]}</span>
        <span className={styles.confidence}>置信度 {enhancement.confidence.toFixed(2)}</span>
        {decided ? (
          <span className={styles.state}>{enhancement.state === 'ACCEPTED' ? '已接受' : '已推翻'}</span>
        ) : null}
      </div>
      {enhancement.verdict === 'ADJUST' && enhancement.adjustment ? (
        <p className={styles.diff}>
          建议：severity {currentRiskLevel ?? '—'} →{' '}
          <strong>{enhancement.adjustment.severity ?? '—'}</strong>
          {enhancement.adjustment.suggestion ? `；${enhancement.adjustment.suggestion}` : null}
        </p>
      ) : null}
      {enhancement.verdict === 'REMOVE' ? <p className={styles.diff}>建议从报告中剔除该条目</p> : null}
      {enhancement.verdict === 'INSERT' ? (
        <p className={styles.diff}>建议作为新问题条目插入报告（AI 增强扫描新发现）</p>
      ) : null}
      <p className={styles.reason}>{enhancement.reason}</p>
      <p className={styles.reasonEn}>{enhancement.reasonEn}</p>
      {enhancement.sourceRefs.length > 0 ? (
        <ul className={styles.refs}>
          {enhancement.sourceRefs.map((ref) => (
            <li key={ref}>{ref}</li>
          ))}
        </ul>
      ) : null}
      {!decided ? (
        <div className={styles.actions}>
          <Button type="primary" size="small" onClick={onAccept}>
            接受建议
          </Button>
          <Button size="small" onClick={onOverturn}>
            推翻
          </Button>
        </div>
      ) : null}
    </section>
  )
}
