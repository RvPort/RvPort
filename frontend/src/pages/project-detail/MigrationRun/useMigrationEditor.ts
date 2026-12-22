import { useEffect, useState } from 'react'
import { skipToken, useQuery, useQueryClient } from '@tanstack/react-query'
import { isAxiosError } from 'axios'

import {
  getAiMigrationEditor,
  getAiMigrationEditorFile,
  getAiMigrationManualCommits,
  saveAiMigrationEdits
} from '@/api/project/ai-migration'
import { listSourceCommits } from '@/api/project/source-workspace'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import type { ApiErrorResponse } from '@/types'
import type { AiMigrationEdit, AiMigrationSavedCommit } from '@/types/project/ai-migration'

import { useProjectTaskEventsConnected } from '../projectTaskEventConnection'
import { projectQueryKeys as keys } from '../queryKeys'
import { sourceWorkspaceQueryKeys } from '../sourceWorkspaceQueryKeys'
import {
  publicationState,
  refreshPublishedSource,
  savedRunHead
} from '../utils/migrationPublication'

export function editorError(error: unknown) {
  const payload = isAxiosError<ApiErrorResponse>(error) ? error.response?.data : undefined
  return payload?.error ?? payload
}

function conflictHead(details: unknown) {
  if (details && typeof details === 'object' && 'currentCommit' in details) {
    return typeof details.currentCommit === 'string' ? details.currentCommit : undefined
  }
}

export function useEditorFile(projectId: string, runId: string, ref: string, path: string) {
  return useQuery({
    queryKey: keys.aiMigrationEditorFile(projectId, runId, ref, path),
    queryFn: ({ signal }) => getAiMigrationEditorFile(runId, ref, path, signal),
    enabled: Boolean(ref && path),
    staleTime: Infinity,
    retry: false
  })
}

export function useMigrationEditor(
  projectId: string,
  runId: string,
  onDirtyChange?: (dirty: boolean) => void,
  initialPublication?: { base: string; commit?: string | null }
) {
  const client = useQueryClient()
  const eventsConnected = useProjectTaskEventsConnected(projectId)
  const sessionKey = `${projectId}:${runId}`
  const [scope, setScope] = useState(sessionKey)
  const [saveError, setSaveError] = useState<unknown>()
  const [checked, setChecked] = useState(false)
  const [pinnedBase, setPinnedBase] = useState<string>()
  const [drafts, setDrafts] = useState(new Map<string, string>())
  const [saved, setSaved] = useState<AiMigrationSavedCommit>()
  if (scope !== sessionKey) {
    setScope(sessionKey)
    setChecked(false)
    setPinnedBase(undefined)
    setDrafts(new Map())
    setSaved(undefined)
    setSaveError(undefined)
  }
  const workspace = useQuery({
    queryKey: keys.aiMigrationEditor(projectId, runId),
    queryFn: ({ signal }) => getAiMigrationEditor(runId, signal),
    staleTime: Infinity,
    refetchOnMount: 'always',
    retry: false
  })
  const project = useQuery({
    queryKey: [...sourceWorkspaceQueryKeys.history(projectId), 'editor-check', runId],
    queryFn: ({ signal }) => listSourceCommits(projectId, null, signal),
    enabled: false,
    retry: false
  })
  const head = workspace.data?.head
  const manualCommits = useQuery({
    queryKey: keys.aiMigrationManualCommits(projectId, runId, head),
    queryFn: ({ signal }) => getAiMigrationManualCommits(runId, signal),
    enabled: Boolean(head && head !== workspace.data?.aiCommit && head !== saved?.commit),
    retry: false
  })
  const base = pinnedBase ?? workspace.data?.head ?? ''
  // 运行仓库与项目源码提交不同，只使用与编辑基准对应的发布回执。
  const receipt = useQuery<AiMigrationSavedCommit>({
    queryKey: keys.aiMigrationSavedPublication(projectId, runId, base),
    queryFn: skipToken
  }).data
  const publication = saved && savedRunHead(saved) === base ? saved : receipt
  const linked =
    base && base === initialPublication?.base
      ? initialPublication.commit
      : publication &&
          savedRunHead(publication) === base &&
          publicationState(publication.published) === 'published'
        ? publication.projectCommit
        : undefined
  const directoryCommit =
    linked && /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/.test(linked) ? linked : undefined
  // manual 列表也包含自动发布的验证报告和优化提交，只有编辑器保存的提交可作为人工补丁。
  const dirty = drafts.size > 0
  const manualHead =
    !dirty &&
    head &&
    head === base &&
    (head === saved?.commit ||
      manualCommits.data?.some((entry) => entry.hash === head && entry.reason === 'editor-save'))
      ? head
      : undefined
  useEffect(() => onDirtyChange?.(dirty), [dirty, onDirtyChange])
  useEffect(() => () => onDirtyChange?.(false), [onDirtyChange])

  const mutation = useSessionMutation({
    sessionKey: `migration-editor:${sessionKey}`,
    active: true,
    onMutate: () => {
      setChecked(false)
      setSaveError(undefined)
    },
    mutationFn: ({ base, changes }: { base: string; changes: AiMigrationEdit[] }) =>
      saveAiMigrationEdits(runId, base, changes),
    onError: (reason) => {
      setSaveError(reason)
      const error = editorError(reason)
      if (error?.code === 'AI_MIGRATION_EDITOR_CONFLICT') {
        void workspace.refetch()
      }
    },
    onSuccess: (result, { base, changes }) => {
      const head = savedRunHead(result)
      if (!head || result.baseCommit !== base || head === base)
        throw new Error('保存结果未包含运行提交，草稿已保留，请回查工作区。')
      void client.invalidateQueries({ queryKey: keys.aiMigrationHistory(projectId, runId) })
      for (const { path, content } of changes) {
        client.setQueryData(keys.aiMigrationEditorFile(projectId, runId, head, path), content)
      }
      client.setQueryData(keys.aiMigrationEditor(projectId, runId), {
        ...workspace.data!,
        head
      })
      void workspace.refetch()
      setPinnedBase(head)
      client.setQueryData(keys.aiMigrationSavedPublication(projectId, runId, head), result)
      setSaved({ ...result, commit: head })
      setDrafts(new Map())
      if (publicationState(result.published) === 'published') {
        refreshPublishedSource(client, projectId, eventsConnected)
      }
    }
  })
  const save = { ...mutation, error: saveError, isError: Boolean(saveError) }
  const update = (path: string, content: string, original: string) => {
    if (save.isPending) return
    setPinnedBase(base)
    setDrafts((previous) => {
      const next = new Map(previous)
      if (content === original) next.delete(path)
      else next.set(path, content)
      return next
    })
  }
  const error = editorError(save.error)
  const refreshedHead = workspace.data?.head
  const latestCommit =
    (refreshedHead && refreshedHead !== base && dirty ? refreshedHead : undefined) ??
    (error?.code === 'AI_MIGRATION_EDITOR_CONFLICT' ? conflictHead(error.details) : undefined)
  const checking = project.isFetching || workspace.isFetching
  const recheck = async () => {
    if (checking || save.isPending) return
    setChecked(false)
    const [run, source] = await Promise.all([workspace.refetch(), project.refetch()])
    if (run.isSuccess && source.isSuccess && run.data.head && source.data.headCommit) {
      setChecked(true)
      void client.invalidateQueries({ queryKey: keys.aiMigrationHistory(projectId, runId) })
    }
  }
  const canSave =
    dirty &&
    Boolean(base) &&
    workspace.isSuccess &&
    !checking &&
    !save.isPending &&
    !latestCommit &&
    (!save.isError || checked)
  const publish = () => {
    if (!canSave) return
    save.mutate({ base, changes: Array.from(drafts, ([path, content]) => ({ path, content })) })
  }
  const continueFromLatest = () => {
    if (!latestCommit || latestCommit !== head || checking || !workspace.isSuccess) return
    setPinnedBase(latestCommit)
    setSaveError(undefined)
  }

  return {
    workspace,
    directoryCommit,
    base,
    drafts,
    update,
    canSave,
    checking,
    checked,
    recheck,
    project,
    publish,
    save,
    saved,
    manualHead,
    latestCommit,
    continueFromLatest
  }
}
