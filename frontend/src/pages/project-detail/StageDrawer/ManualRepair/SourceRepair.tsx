import { useEffect, useRef, useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { Alert, Button, Flex, Input, Modal, Popconfirm } from 'antd'
import { isAxiosError } from 'axios'

import { abortRepair, beginRepair, submitRepair } from '@/api/project/source-workspace'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import type { RepairBase, SourceCommitFile, SourceSession } from '@/types/project/source-workspace'
import { feedback } from '@/utils/feedback'
import { generateUuid } from '@/utils/uuid'

import { assessmentReviewQueryKeys } from '../../assessmentReviewQueryKeys'
import CommitDirectory from '../../components/CommitDirectory'
import { refreshPublishedSource } from '../../utils/migrationPublication'
import { type DraftFile, operationsFor, readDraft } from './repairDraft'

import styles from './SourceRepair.module.scss'

export default function SourceRepair({
  projectId,
  base,
  close,
  onDirtyChange
}: {
  projectId: string
  base: RepairBase
  close: () => void
  onDirtyChange?: (dirty: boolean) => void
}) {
  const client = useQueryClient()
  const [files, setFiles] = useState<DraftFile[]>([])
  const [path, setPath] = useState('')
  const [name, setName] = useState('')
  const [summary, setSummary] = useState('')
  const [notice, setNotice] = useState('')
  const [session, setSession] = useState<SourceSession>()
  const [beginKey] = useState(generateUuid)
  const [abortKey] = useState(generateUuid)
  const [attempted, setAttempted] = useState(false)
  const [abortFailed, setAbortFailed] = useState(false)
  const submission = useRef<{ body: string; key: string }>(null)
  const [modal, holder] = Modal.useModal()
  const reader = useRef<AbortController>(null)
  const [loading, setLoading] = useState(false)
  const active = files.find((file) => file.path === path)
  const changed = files.some((file) => !file.hash || file.deleted || file.text !== file.original)
  const dirty = attempted || changed
  useEffect(() => () => reader.current?.abort(), [])
  useEffect(() => {
    onDirtyChange?.(dirty)
    function warn(e: BeforeUnloadEvent) {
      e.preventDefault()
      e.returnValue = ''
    }
    if (dirty) window.addEventListener('beforeunload', warn)
    return () => {
      window.removeEventListener('beforeunload', warn)
      onDirtyChange?.(false)
    }
  }, [dirty, onDirtyChange])
  const mutation = useSessionMutation({
    active: true,
    sessionKey: beginKey,
    mutationFn: async (abort: boolean, isCurrent) => {
      const edits = abort ? [] : operationsFor(files)
      if (!abort && !edits.length) throw new Error('请先修改文件。')
      if (abort && !session) return
      setAttempted(true)
      const lease = session ?? (await beginRepair(projectId, base, beginKey))
      if (!isCurrent()) return
      setSession(lease)
      if (abort) {
        await abortRepair(projectId, lease.sessionId, abortKey)
        return
      }
      if (lease.baseCommit !== base.expectedHeadCommit)
        throw new Error('源码已更新，请重新打开修复。')
      if (Date.parse(lease.expiresAt) <= Date.now())
        throw new Error('编辑会话已过期，请复制草稿后重新打开修复。')
      const body = JSON.stringify([summary.trim(), edits])
      if (submission.current?.body !== body) submission.current = { body, key: generateUuid() }
      return submitRepair(projectId, lease, summary.trim(), edits, submission.current.key)
    },
    onMutate: () => setNotice(''),
    onError: (error, aborting) => {
      if (aborting) {
        setAbortFailed(true)
        setNotice('未能确认编辑会话已结束。再次取消可放弃本地草稿并等待会话过期。')
        return
      }
      const message = isAxiosError(error)
        ? error.response?.data?.error?.message
        : error instanceof Error
          ? error.message
          : undefined
      setNotice((message || '未能确认提交结果，请重试相同操作') + ' 草稿已保留。')
    },
    onSuccess: (result) => {
      if (result)
        feedback.success(
          result.status === 'NO_CHANGES'
            ? '源码没有变化'
            : '已生成源码提交 ' + result.commit.slice(0, 8) + '，请前往源码管理确认基线。'
        )
      refreshPublishedSource(client, projectId, false)
      void client.invalidateQueries({ queryKey: assessmentReviewQueryKeys.project(projectId) })
      close()
    }
  })
  const busy = mutation.isPending
  const cancel = () => {
    if (busy) return
    if (!dirty) {
      close()
      return
    }
    modal.confirm({
      title: '放弃本次人工修复？',
      content: abortFailed
        ? '未保存的修改将丢失。编辑会话可能持续到期，关闭后请在源码管理核对提交。'
        : '未保存的修改将丢失。',
      okText: '放弃修复',
      cancelText: '继续编辑',
      okButtonProps: { danger: true },
      onOk: () =>
        session && !abortFailed && Date.parse(session.expiresAt) > Date.now()
          ? mutation.mutateAsync(true)
          : close()
    })
  }
  const select = async (file: SourceCommitFile) => {
    if (busy) return
    reader.current?.abort()
    setLoading(false)
    if (files.some((row) => row.path === file.path)) {
      setPath(file.path)
      return
    }
    const controller = new AbortController()
    reader.current = controller
    setLoading(true)
    try {
      const row = await readDraft(projectId, base.expectedHeadCommit, file, controller.signal)
      if (!controller.signal.aborted) {
        setFiles((old) => [...old, row])
        setPath(row.path)
        setNotice('')
      }
    } catch (error) {
      if (!controller.signal.aborted)
        setNotice(error instanceof Error ? error.message : '读取失败，请重试。')
    } finally {
      if (!controller.signal.aborted) setLoading(false)
    }
  }
  const update = (change: Partial<DraftFile>) =>
    setFiles((old) => old.map((row) => (row.path === path ? { ...row, ...change } : row)))
  return (
    <Modal
      open
      title="人工修复源码"
      width={1100}
      onCancel={cancel}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: false }}
      footer={
        <Flex gap={8}>
          <Input
            aria-label="修复说明"
            maxLength={4096}
            placeholder="简述本次修复"
            disabled={busy}
            value={summary}
            onChange={(e) => setSummary(e.target.value)}
          />
          <Button disabled={busy} onClick={cancel}>
            取消
          </Button>
          <Popconfirm
            title="提交所列文件的修改？"
            description="保存后需要重新确认分析基线。"
            onConfirm={() => mutation.mutate(false)}
            disabled={!changed || !summary.trim() || loading || busy}
          >
            <Button type="primary" loading={busy} disabled={!changed || !summary.trim() || loading}>
              提交修复
            </Button>
          </Popconfirm>
        </Flex>
      }
    >
      {holder}
      <p>
        源码 {base.expectedHeadCommit.slice(0, 8)} · 草稿仅保存在当前窗口。
        {session && '会话到期时间 ' + new Date(session.expiresAt).toLocaleString()}
      </p>
      {notice && <Alert type="warning" title={notice} />}
      <div className={styles.workbench}>
        <div>
          <Input.Search
            disabled={busy || loading}
            placeholder="新增文件相对路径"
            enterButton="新增"
            value={name}
            onChange={(e) => setName(e.target.value)}
            onSearch={(value) => {
              const path = value.trim()
              if (!path) return
              if (files.some((f) => f.path === path)) {
                setNotice('文件已打开，请直接编辑。')
                setPath(path)
                return
              }
              setNotice('')
              setFiles([...files, { path, original: '', text: '' }])
              setName('')
              setPath(path)
            }}
          />
          <CommitDirectory
            commit={base.expectedHeadCommit}
            projectId={projectId}
            onSelect={(row) => void select(row)}
          />
        </div>
        <Flex vertical gap={8}>
          <Flex wrap gap={4}>
            {files.map((file) => (
              <Button
                size="small"
                key={file.path}
                type={file.path === path ? 'primary' : 'default'}
                disabled={busy || loading}
                onClick={() => setPath(file.path)}
              >
                {file.path}{' '}
                {file.deleted ? '（删除）' : !file.hash || file.original !== file.text ? '*' : ''}
              </Button>
            ))}
          </Flex>
          {loading ? (
            '正在读取文件…'
          ) : active ? (
            <>
              <Input.TextArea
                aria-label="源码内容"
                rows={18}
                value={active.text}
                disabled={busy || active.deleted}
                onChange={(e) => update({ text: e.target.value })}
              />
              <Flex gap={8}>
                <Button
                  disabled={busy}
                  onClick={() => {
                    setFiles(files.filter((f) => f.path !== path))
                    setPath('')
                  }}
                >
                  撤销此文件修改
                </Button>
                {active.hash && (
                  <Button
                    danger
                    disabled={busy}
                    onClick={() => update({ deleted: !active.deleted })}
                  >
                    {active.deleted ? '恢复文件' : '标记删除'}
                  </Button>
                )}
              </Flex>
            </>
          ) : (
            '从目录选择文件，或输入相对路径新增文件。'
          )}
        </Flex>
      </div>
    </Modal>
  )
}
