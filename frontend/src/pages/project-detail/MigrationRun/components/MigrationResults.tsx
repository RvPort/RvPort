import { type ReactNode, useState } from 'react'

import type { AiMigrationResult } from '@/types/project/ai-migration'

import type { PatchLine } from '../patch'
import type { summarizeMigrationPatch } from '../patch'
import Conclusions from './Conclusions'
import ChangeCard from './ResultChangeCard'

import styles from './Results.module.scss'

type Tab = 'files' | 'conclusions' | 'record'

export default function MigrationResults({
  artifactVersion,
  ready,
  reviewing,
  patch,
  lines,
  result,
  notice,
  onReview,
  children
}: {
  artifactVersion?: number
  ready: boolean
  reviewing: boolean
  patch?: ReturnType<typeof summarizeMigrationPatch>
  lines: Map<string, PatchLine[]>
  result?: AiMigrationResult
  notice: ReactNode
  onReview: (trigger: HTMLButtonElement, path?: string, id?: string) => void
  children: (hidden: boolean) => ReactNode
}) {
  const [readConclusions, setReadConclusions] = useState(false)
  const [selection, setSelection] = useState<Tab>()
  const changes = patch?.files.length ? patch : undefined
  const tabs: { id: Tab; label: string; count?: number }[] = []
  if (changes)
    tabs.push({ id: 'files', label: '代码变更', count: changes.totals && changes.files.length })
  if (result || (!changes && patch?.totals))
    tabs.push({ id: 'conclusions', label: '迁移结论', count: result?.entries.length })
  tabs.push({ id: 'record', label: '执行记录' })
  const tab = tabs.find(({ id }) => id === selection)?.id ?? tabs[0].id
  if (ready && tab === 'conclusions' && !readConclusions) setReadConclusions(true)
  return (
    <>
      <div className={styles.panels} hidden={reviewing}>
        {ready && (
          <nav className={styles.tabs} aria-label="迁移成果">
            {tabs.map(({ id, label, count }) => (
              <button
                type="button"
                key={id}
                aria-pressed={tab === id}
                onClick={() => setSelection(id)}
              >
                {label}
                {count !== undefined && <span>{count}</span>}
              </button>
            ))}
          </nav>
        )}
        {notice}
        {ready && changes && (
          <div className={styles.scrollBody} hidden={tab !== 'files'}>
            <ChangeCard key={artifactVersion} patch={changes} lines={lines} onReview={onReview} />
          </div>
        )}
        {ready && readConclusions && tabs.some(({ id }) => id === 'conclusions') && (
          <section
            className={styles.scrollBody}
            hidden={tab !== 'conclusions'}
            aria-label="迁移结论"
          >
            {result ? (
              <Conclusions
                entries={result.entries}
                missingCount={result.missingCount}
                noChanges={!changes && Boolean(patch?.totals)}
                onReview={onReview}
              />
            ) : (
              <strong>本次未修改源码</strong>
            )}
          </section>
        )}
      </div>
      {children(reviewing || (ready && tab !== 'record'))}
    </>
  )
}
