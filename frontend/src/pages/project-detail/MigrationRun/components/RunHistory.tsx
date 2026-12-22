import { useState } from 'react'
import { HistoryOutlined } from '@ant-design/icons'
import { Alert, Button, Flex, Input, Radio, Select } from 'antd'
import { isAxiosError } from 'axios'

import BaseModal from '@/components/BaseModal'
import type { AiMigrationRollbackRequest, AiMigrationRun } from '@/types/project/ai-migration'
import { formatDateTime } from '@/utils/display'
import { generateUuid } from '@/utils/uuid'

import { isActiveMigration } from '../runs'
import { useMigrationHistory, type useMigrationVersion } from '../useMigrationHistory'

import styles from '../index.module.scss'

const rollbackModes = [
  {
    value: 'hard',
    label: '恢复所选提交',
    description: '恢复所选提交的源码，并丢弃工作区中的未提交修改。'
  },
  {
    value: 'commit',
    label: '保留工作区并回退提交',
    description: '将提交位置回退到所选版本，保留当前工作区内容。'
  },
  {
    value: 'working-tree',
    label: '丢弃未提交修改',
    description: '清除工作区中的未提交修改，恢复到当前提交。'
  }
] as const

export default function RunHistory({
  projectId,
  run,
  initialPath,
  version,
  readOnly,
  expanded
}: {
  projectId: string
  run: AiMigrationRun
  version: ReturnType<typeof useMigrationVersion>
  initialPath?: string
  expanded?: boolean
  readOnly?: boolean
}) {
  const [pathOverride, setPath] = useState<string>()
  const [dialog, setDialog] = useState<'source' | 'rollback'>()
  const [target, setTarget] = useState<AiMigrationRollbackRequest['target']>()
  const path = pathOverride ?? initialPath ?? ''
  const model = useMigrationHistory(projectId, run, dialog === 'source' ? path : '', version)
  const { entry, history, rollback, workspace, attempt } = model
  const active = isActiveMigration(run.status)
  if (!entry) {
    const errorStatus = isAxiosError(history.error) ? history.error.response?.status : undefined
    if (
      !active &&
      (errorStatus === 404 || errorStatus === 409 || (history.isSuccess && !history.data.length))
    ) {
      return <Alert type="info" title="此运行没有可用的版本历史。" />
    }
    return run.status === 'SUCCEEDED' && history.isError ? (
      <Alert
        type="warning"
        title="版本历史读取失败"
        action={
          <Button size="small" onClick={() => void history.refetch()}>
            重新读取
          </Button>
        }
      />
    ) : null
  }
  const locked =
    readOnly ||
    !version.current ||
    active ||
    rollback.isPending ||
    history.isFetching ||
    history.isError
  const snapshot = workspace.isSuccess && !workspace.isFetching ? workspace.data : undefined
  const hasSnapshot = Boolean(snapshot?.headCommit) && Number.isInteger(snapshot?.workspaceVersion)
  const canConfirm =
    !locked &&
    (Boolean(attempt) ||
      (hasSnapshot && Boolean(target) && (target === 'working-tree' || !entry.current)))

  const confirmRollback = () => {
    if (!canConfirm) return
    let submission = attempt
    if (!submission) {
      if (!target || !snapshot) return
      submission = {
        key: generateUuid(),
        body: {
          target,
          ...(target === 'working-tree' ? {} : { commitHash: entry.hash }),
          expectedProjectHeadCommit: snapshot.headCommit,
          expectedWorkspaceVersion: snapshot.workspaceVersion
        }
      }
    }
    rollback.mutate(
      { ...submission, resume: Boolean(attempt) },
      {
        onSuccess: (result) => {
          if (result.state === 'COMPLETED') setDialog(undefined)
        }
      }
    )
  }

  const content = (
    <section className={styles.history} aria-label="运行版本历史">
      <div className={styles.historyToolbar}>
        {(!active || expanded) && (
          <h3>
            <HistoryOutlined aria-hidden />
            版本历史
          </h3>
        )}
        <Select
          className={styles.historySelect}
          size="small"
          aria-label="历史提交"
          value={entry.hash}
          onChange={model.select}
          disabled={rollback.isPending || Boolean(attempt)}
          options={history.data?.map((item) => ({
            value: item.hash,
            label: `${item.shortHash} · ${item.structured ? item.label : item.message}${item.current ? ' · 当前版本' : ''}`
          }))}
        />
        <span className={styles.historyTime} title={entry.hash}>
          {formatDateTime(entry.time)}
        </span>
        <div className={styles.historyActions}>
          {entry.current ? null : (
            <Button type="text" size="small" onClick={() => setDialog('source')}>
              查看该版本文件
            </Button>
          )}
          {active || readOnly ? null : (
            <Button
              type="text"
              size="small"
              disabled={locked}
              onClick={() => {
                setTarget(attempt?.body.target)
                model.prepareRollback()
                setDialog('rollback')
              }}
            >
              {entry.current ? '丢弃未提交修改' : '回滚到此版本'}
            </Button>
          )}
        </div>
      </div>
      {model.rolledBack ? (
        <Alert type="success" title="回滚请求已完成，版本与产物已重新读取。" showIcon />
      ) : null}
      <BaseModal
        visible={dialog === 'source' && !entry.current}
        title="查看历史版本文件"
        width={800}
        footer={null}
        onCancel={() => setDialog(undefined)}
      >
        <Flex vertical gap={12}>
          <code title={entry.hash}>
            {entry.shortHash} · {formatDateTime(entry.time)}
          </code>
          <label>
            源码相对路径
            <Input
              value={path}
              placeholder="例如 src/main.c"
              onChange={(event) => setPath(event.target.value)}
            />
          </label>
          {path && !model.safePath ? (
            <p role="alert">请输入源码内的相对路径。</p>
          ) : model.file.isFetching ? (
            <p role="status">正在读取历史源码…</p>
          ) : model.file.isError ? (
            <p role="alert">此版本的文件不可用，请核对文件路径和提交。</p>
          ) : model.file.isSuccess ? (
            <pre className={styles.historySource} aria-label="历史源码">
              {model.file.data || '（空文件）'}
            </pre>
          ) : null}
        </Flex>
      </BaseModal>
      <BaseModal
        visible={!readOnly && dialog === 'rollback'}
        title="确认回滚迁移版本"
        busy={rollback.isPending}
        onCancel={() => setDialog(undefined)}
        footer={
          <Flex gap={8}>
            <Button disabled={rollback.isPending} onClick={() => setDialog(undefined)}>
              取消
            </Button>
            <Button
              danger
              type="primary"
              disabled={!canConfirm}
              loading={rollback.isPending}
              onClick={confirmRollback}
            >
              {attempt ? '重试同一请求' : '确认回滚'}
            </Button>
          </Flex>
        }
      >
        <Flex vertical gap={12}>
          <div>
            当前迁移提交：<code>{version.current?.shortHash}</code>
          </div>
          <div>
            所选提交：<code>{entry.shortHash}</code>
          </div>
          {attempt || hasSnapshot ? (
            <div>
              项目源码版本：
              <code>
                {(attempt?.body.expectedProjectHeadCommit ?? snapshot?.headCommit)?.slice(0, 8)}
              </code>
            </div>
          ) : workspace.isFetching ? (
            <div role="status">正在读取项目源码版本…</div>
          ) : (
            <Alert
              type="warning"
              title="无法确认项目源码版本。"
              action={
                <Button size="small" onClick={() => void workspace.refetch()}>
                  重新读取
                </Button>
              }
            />
          )}
          <Radio.Group
            aria-label="回滚方式"
            value={target}
            onChange={(event) => setTarget(event.target.value)}
          >
            <Flex vertical gap={8}>
              {rollbackModes.map((mode) => (
                <Radio
                  key={mode.value}
                  value={mode.value}
                  disabled={
                    rollback.isPending ||
                    Boolean(attempt) ||
                    (entry.current && mode.value !== 'working-tree')
                  }
                >
                  {mode.label}
                </Radio>
              ))}
            </Flex>
          </Radio.Group>
          {target ? (
            <div role="note">
              <p>{rollbackModes.find((mode) => mode.value === target)?.description}</p>
              {target === 'hard' ? (
                <p>如果本次运行曾发布，回滚也会更新项目源码。请先核对项目版本。</p>
              ) : (
                <p>此操作只改变迁移工作区，不发布到项目源码。</p>
              )}
              <p>无法预览完整文件差异。回滚后请重新验证，原验证记录仅供参考。</p>
            </div>
          ) : null}
          {model.error ? <Alert type="error" title={model.error} showIcon /> : null}
        </Flex>
      </BaseModal>
    </section>
  )
  return active && !expanded ? (
    <details className={styles.runningHistory}>
      <summary>版本历史</summary>
      {content}
    </details>
  ) : (
    content
  )
}
