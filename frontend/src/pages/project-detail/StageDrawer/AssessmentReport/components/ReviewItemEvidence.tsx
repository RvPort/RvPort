import { Button, Tag } from 'antd'
import type { ReactNode } from 'react'

import ContentState from '@/components/ContentState'
import type { ReviewItemDetail } from '@/types/project/assessment-review'

import { reviewItemTitle } from '../../utils/findingTitle'
import {
  itemSource,
  reviewEvidenceText,
  type ReviewLocation,
  reviewLocations,
  reviewStateColors,
  reviewStateLabels
} from '../reviewPresentation'
import { EnhancementCard } from './EnhancementCard'
import ReviewItemHistory from './ReviewItemHistory'

import browserStyles from './AssessmentReviewBrowser.module.scss'
import styles from './AssessmentWorkspace.module.scss'

const labels: Record<string, string> = {
  description: '说明',
  evidence: '证据',
  reason: '判断依据',
  suggestion: '修复建议',
  repairReason: '修复原因',
  snippet: '源码片段',
  message: '说明'
}
export function EvidenceText({ value }: { value: Record<string, unknown> | null | undefined }) {
  if (!value || !Object.keys(value).length)
    return <p className={browserStyles.evidenceEmpty}>暂无补充依据</p>
  const entries = Object.entries(labels).filter(
    ([key]) => typeof value[key] === 'string' && value[key]
  )
  const english = Object.entries(labels).filter(
    ([key]) => typeof value[`${key}En`] === 'string' && value[`${key}En`]
  )
  return (
    <>
      <dl className={browserStyles.evidenceFields}>
        {entries.map(([key, label]) => (
          <div key={key}>
            <dt>{label}</dt>
            <dd className={key === 'snippet' ? browserStyles.snippet : undefined}>
              {key === 'snippet' ? String(value[key]) : reviewEvidenceText(String(value[key]))}
            </dd>
          </div>
        ))}
      </dl>
      {english.length ? (
        <details className={browserStyles.evidenceDisclosure}>
          <summary>英文内容</summary>
          <dl className={browserStyles.evidenceFields}>
            {english.map(([key, label]) => (
              <div key={key}>
                <dt>{label}</dt>
                <dd lang="en">{String(value[`${key}En`])}</dd>
              </div>
            ))}
          </dl>
        </details>
      ) : null}
      <details className={browserStyles.evidenceDisclosure}>
        <summary>查看完整依据</summary>
        <pre>{JSON.stringify(value, null, 2)}</pre>
      </details>
    </>
  )
}
const risks: Record<string, { label: string; color: string }> = {
  CRITICAL: { label: '严重', color: 'red' },
  HIGH: { label: '高风险', color: 'volcano' },
  MEDIUM: { label: '中风险', color: 'orange' },
  LOW: { label: '低风险', color: 'blue' },
  INFO: { label: '信息', color: 'default' },
  COMMENT: { label: '说明', color: 'default' }
}
export default function ReviewItemEvidence({
  item,
  loading,
  error,
  emptyDescription = '选择问题查看依据。',
  retry,
  onLocation,
  actions,
  onAcceptEnhancement,
  onOverturnEnhancement
}: {
  item?: ReviewItemDetail
  loading: boolean
  error: boolean
  emptyDescription?: string
  retry: () => void
  onLocation: (location: ReviewLocation) => void
  actions?: ReactNode
  onAcceptEnhancement?: (itemId: string) => void
  onOverturnEnhancement?: (itemId: string) => void
}) {
  const title = item && reviewItemTitle(item)
  const risk = item?.riskLevel ? risks[item.riskLevel.toUpperCase()] : undefined
  return (
    <section
      className={`${styles.evidencePane} ${browserStyles.evidencePane}`}
      aria-label="复核依据"
    >
      <div className={styles.paneHeading}>
        <strong>复核依据</strong>
        {!actions ? <small>只读</small> : null}
      </div>
      {loading ? (
        <ContentState compact kind="loading" description="正在读取问题依据" />
      ) : error ? (
        <ContentState compact kind="error" description="问题详情加载失败">
          <Button onClick={retry}>重试问题详情</Button>
        </ContentState>
      ) : item ? (
        <div className={browserStyles.evidenceContent} tabIndex={0} aria-label="复核依据内容">
          <header className={browserStyles.evidenceIdentity}>
            <div className={browserStyles.evidenceTitle}>
              <h3 title={title}>{title}</h3>
              <Tag color={reviewStateColors[item.reviewState]}>
                {reviewStateLabels[item.reviewState]}
              </Tag>
            </div>
            {actions}
            <div className={browserStyles.evidenceMeta}>
              <span>{itemSource(item)}</span>
              {risk ? (
                <Tag color={risk.color}>{risk.label}</Tag>
              ) : item.riskLevel ? (
                <Tag>{item.riskLevel}</Tag>
              ) : null}
              {item.findingKind ? <span>{item.findingKind}</span> : null}
            </div>
            {reviewLocations(item).length ? (
              <div className={browserStyles.evidenceLocations}>
                {reviewLocations(item).map((location) => (
                  <Button
                    key={`${location.fileKey}:${location.line}`}
                    type="link"
                    onClick={() => onLocation(location)}
                  >
                    {location.path}:{location.line}
                  </Button>
                ))}
              </div>
            ) : (
              <p className={browserStyles.evidenceEmpty}>
                该问题没有源码定位，可从目录选择文件浏览。
              </p>
            )}
          </header>
          {item.exclusionReason ? (
            <section className={browserStyles.evidenceSection}>
              <h4>排除原因</h4>
              <p>{item.exclusionReason}</p>
            </section>
          ) : null}
          <section className={browserStyles.evidenceSection}>
            <h4>原始证据</h4>
            <EvidenceText value={item.originalEvidence ?? item.originalSnapshot} />
          </section>
          {item.aiReview ? (
            <section className={`${browserStyles.evidenceSection} ${browserStyles.aiEvidence}`}>
              <h4>AI 复核依据</h4>
              <EvidenceText value={item.aiReview} />
            </section>
          ) : null}
          {item.enhancement && item.enhancement.state !== 'OVERTURNED' && item.enhancement.verdict !== 'KEEP' ? (
            <EnhancementCard
              enhancement={item.enhancement}
              currentRiskLevel={item.riskLevel}
              onAccept={() => onAcceptEnhancement?.(item.enhancement!.itemId)}
              onOverturn={() => onOverturnEnhancement?.(item.enhancement!.itemId)}
            />
          ) : null}
          {item.enhancement && item.enhancement.state === 'PROPOSED' && item.enhancement.verdict === 'INSERT' ? null : null}
          {item.manualDetails ? (
            <section className={browserStyles.evidenceSection}>
              <h4>人工说明</h4>
              <EvidenceText value={item.manualDetails} />
            </section>
          ) : null}
          {Object.keys(item.inheritance ?? {}).length ? (
            <section className={browserStyles.evidenceSection}>
              <h4>处置继承</h4>
              <EvidenceText value={item.inheritance} />
            </section>
          ) : null}
          <section className={browserStyles.evidenceSection}>
            <ReviewItemHistory key={item.id} reportId={item.reportId} itemId={item.id} />
          </section>
        </div>
      ) : (
        <p className={styles.noFiles}>{emptyDescription}</p>
      )}
    </section>
  )
}
