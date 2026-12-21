import { useLayoutEffect, useRef } from 'react'

import type {
  AiMigrationOptimization,
  AiMigrationRun,
  AiMigrationVerification
} from '@/types/project/ai-migration'

import { verificationLabel } from '../../components/VerificationPanel/presentation'
import type { useMigrationVersion } from '../useMigrationHistory'
import RunHistory from './RunHistory'
import { Identifier } from './RunInformation'
import { reportVerification } from './workflowPresentation'

import styles from './RunInformation.module.scss'

export default function VersionDetails({
  version,
  run,
  path,
  readOnly,
  records,
  optimizations,
  visible,
  onBack
}: {
  version: ReturnType<typeof useMigrationVersion>
  run: AiMigrationRun
  path?: string
  readOnly: boolean
  optimizations?: AiMigrationOptimization[]
  records?: AiMigrationVerification[]
  visible: boolean
  onBack: () => void
}) {
  const back = useRef<HTMLButtonElement>(null)
  useLayoutEffect(() => {
    if (visible) back.current?.focus()
  }, [visible])
  const { history, entry, current } = version
  const baseline = history.data?.find((item) => item.reason === 'first-init')
  const report = reportVerification(entry, history.data, records)
  const matches = !entry?.hash
    ? []
    : records?.flatMap((item) => {
        const roles = [
          item.summary?.verifiedHead === entry?.hash && '验证输入',
          item.summary?.verifyEndHead === entry?.hash && '验证结束',
          report?.id === item.id && '报告更新'
        ].filter(Boolean)
        return roles.length ? [{ item, roles }] : []
      })
  const related = !entry?.hash
    ? []
    : optimizations?.flatMap((item) => {
        const roles = [
          item.summary?.verifiedHead === entry?.hash && '优化输入',
          item.summary?.appliedCommit === entry?.hash && '优化提交'
        ].filter(Boolean)
        return roles.length ? [{ item, roles }] : []
      })
  return (
    <div className={styles.history}>
      <button type="button" className={styles.link} ref={back} onClick={onBack}>
        返回工作区
      </button>
      <RunHistory
        expanded
        projectId={run.projectId}
        run={run}
        version={version}
        readOnly={readOnly}
        initialPath={path}
      />
      {entry && (
        <dl aria-label="版本详情">
          <div>
            <dt>当前迁移版本</dt>
            <dd>
              <Identifier value={current?.hash} />
            </dd>
          </div>
          <div>
            <dt>选中版本</dt>
            <dd>
              <code>{entry.hash}</code>
              {entry.current ? '（当前版本）' : '（仅查看）'}
            </dd>
          </div>
          <div>
            <dt>来源</dt>
            <dd>{(entry.structured ? entry.label : entry.message) || '未知'}</dd>
          </div>
          <div>
            <dt>比较范围</dt>
            <dd>
              {baseline ? (
                <>
                  迁移仓库初始提交 <Identifier value={baseline.hash} /> →{' '}
                  <Identifier value={entry.hash} />
                </>
              ) : (
                '初始提交未知'
              )}
            </dd>
          </div>
          <div>
            <dt>关联验证</dt>
            <dd>
              {matches?.length
                ? matches.map(({ item, roles }) => (
                    <div key={item.id}>
                      <Identifier value={item.id} /> · {verificationLabel(item)} ·{' '}
                      {roles.join('、')}
                    </div>
                  ))
                : '暂无可确认的关联验证'}
            </dd>
          </div>
          {related?.length ? (
            <div>
              <dt>关联优化</dt>
              <dd>
                {related.map(({ item, roles }) => (
                  <div key={item.id}>
                    <Identifier value={item.id} /> · {roles.join('、')}
                    {item.verifyRunId && (
                      <>
                        {' '}
                        · 关联验证 <Identifier value={item.verifyRunId} />
                      </>
                    )}
                  </div>
                ))}
              </dd>
            </div>
          ) : null}
        </dl>
      )}
    </div>
  )
}
