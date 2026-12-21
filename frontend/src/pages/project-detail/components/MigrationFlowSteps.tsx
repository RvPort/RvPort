import { Activity, type ReactNode, useId, useLayoutEffect, useRef, useState } from 'react'

import { codeStyle } from '@/styles/codeTheme'
import { workflowPaletteStyle } from '@/theme'

import { type MigrationFlowStep, migrationStepTitles } from './migrationFlow'

import styles from './MigrationFlowSteps.module.scss'

const initialSteps: MigrationFlowStep[] = [
  { title: migrationStepTitles[0], label: '待启动', status: 'wait' },
  { title: migrationStepTitles[1], label: '等待迁移完成', status: 'wait' },
  { title: migrationStepTitles[2], label: '等待验证通过', status: 'wait' }
]

interface Props {
  children: ReactNode | ((showVerification: () => void) => ReactNode)
  steps?: MigrationFlowStep[]
  reviewing?: boolean
  information?: ReactNode
  versions?: ReactNode
  showingVersions?: boolean
  onExitVersions?: () => void
  verification?: ReactNode | ((open: () => void) => ReactNode)
  optimization?: ReactNode
  initialStep?: number
}

export default function MigrationFlowSteps({
  children,
  steps,
  reviewing,
  information,
  versions,
  showingVersions,
  onExitVersions,
  verification,
  optimization,
  initialStep
}: Props) {
  const panelId = useId()
  const [selection, setSelection] = useState<number>()
  // 只在首次读到执行状态时自动定位，轮询与任务完成不改变用户的阅读位置。
  if (reviewing && selection !== 0) setSelection(0)
  else if (selection === undefined && initialStep !== undefined) setSelection(initialStep)
  const selected = selection ?? 0
  const current =
    (selected === 1 && !verification) || (selected === 2 && !optimization) ? 0 : selected
  const content = useRef<HTMLDivElement>(null)
  // 首次进入后保留各阶段的标签、展开项和滚动容器，隐藏时暂停副作用。
  const [visited, setVisited] = useState<number[]>([])
  if (current && !visited.includes(current)) setVisited([...visited, current])
  const previous = useRef(current)
  const select = (next: number) => {
    onExitVersions?.()
    setSelection(next)
  }
  useLayoutEffect(() => {
    if (previous.current !== current) {
      previous.current = current
      content.current?.focus({ preventScroll: true })
    }
  }, [current])

  return (
    <div
      className={styles.frame}
      data-review={reviewing || undefined}
      style={{ ...workflowPaletteStyle, ...codeStyle }}
    >
      <div className={styles.layout}>
        <aside className={styles.rail} aria-label="迁移流程" hidden={reviewing}>
          <div className={styles.navigation}>
            <h3>{steps ? '本次运行' : '迁移流程'}</h3>
            <ol className={styles.steps} aria-label="迁移进度">
              {(steps ?? initialSteps).map(({ title, label, status }, index) => {
                const name = title + '，' + label
                const content = (
                  <>
                    <span className={styles.marker} aria-hidden>
                      {status === 'finish' ? '✓' : status === 'error' ? '!' : index + 1}
                    </span>
                    <span>
                      {index === 1 ? '构建验证' : title}
                      <small>{label}</small>
                    </span>
                  </>
                )
                return (
                  <li
                    key={title}
                    data-status={status}
                    aria-label={name}
                    aria-current={status === 'process' ? 'step' : undefined}
                  >
                    {(index === 2 ? optimization : verification) ? (
                      <button
                        type="button"
                        className={styles.step}
                        aria-label={name}
                        aria-pressed={!showingVersions && index === current}
                        aria-controls={panelId}
                        onClick={() => select(index)}
                      >
                        {content}
                      </button>
                    ) : (
                      <div className={styles.step}>{content}</div>
                    )}
                  </li>
                )
              })}
            </ol>
          </div>
          {information && <div className={styles.information}>{information}</div>}
        </aside>
        <div id={panelId} ref={content} tabIndex={-1} className={styles.content}>
          <div className={styles.pane} hidden={current !== 0 || showingVersions}>
            {typeof children === 'function' ? children(() => select(1)) : children}
          </div>
          {visited.includes(1) && verification && (
            <Activity mode={current === 1 && !showingVersions ? 'visible' : 'hidden'}>
              <div className={styles.pane}>
                {typeof verification === 'function' ? verification(() => select(2)) : verification}
              </div>
            </Activity>
          )}
          {visited.includes(2) && optimization && (
            <Activity mode={current === 2 && !showingVersions ? 'visible' : 'hidden'}>
              <div className={styles.pane}>{optimization}</div>
            </Activity>
          )}
          {versions && (
            <div className={styles.pane} hidden={!showingVersions}>
              {versions}
            </div>
          )}
        </div>
      </div>
    </div>
  )
}
