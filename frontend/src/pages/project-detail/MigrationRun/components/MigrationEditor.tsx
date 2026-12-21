import { lazy, type ReactNode, Suspense, useMemo, useState } from 'react'
import { Alert, Button, Modal, Segmented } from 'antd'

import { getAiMigrationManualPatchUrl } from '@/api/project/ai-migration'
import ContentState from '@/components/ContentState'
import MonacoEditor from '@/components/MonacoEditor'
import { sourceLanguage } from '@/utils/sourceLanguage'

import CommitDirectory from '../../components/CommitDirectory'
import SourceDirectory from '../../components/SourceDirectory'
import SourcePathTree from '../../components/SourceDirectory/SourcePathTree'
import { savedPublicationMessage } from '../../utils/migrationPublication'
import { editorError, useEditorFile, useMigrationEditor } from '../useMigrationEditor'
import MigrationViewTitle from './MigrationViewTitle'

import styles from './MigrationEditor.module.scss'

const Diff = lazy(async () => {
  const [, { DiffEditor }] = await Promise.all([
    import('@/components/MonacoEditor/configureMonaco'),
    import('@monaco-editor/react')
  ])
  return { default: DiffEditor }
})

type Mode = 'edit' | 'draft' | 'saved' | 'latest'
export default function MigrationEditor({
  projectId,
  runId,
  initialPath,
  initialPublication,
  onReturn,
  onTitleChange,
  onDirtyChange,
  blocked
}: {
  projectId: string
  runId: string
  blocked?: boolean
  initialPath?: string
  initialPublication?: { base: string; commit?: string | null }
  onReturn: () => void
  onTitleChange?: (title: ReactNode) => void
  onDirtyChange?: (dirty: boolean) => void
}) {
  const {
    workspace,
    directoryCommit,
    canSave,
    recheck,
    checking,
    checked,
    project,
    base,
    drafts,
    update,
    publish,
    save,
    saved,
    manualHead,
    latestCommit,
    continueFromLatest
  } = useMigrationEditor(projectId, runId, onDirtyChange, initialPublication)
  const [directory, setDirectory] = useState(false)
  const [extra, setExtra] = useState<{ commit: string; paths: string[] }>()
  const [selection, setSelection] = useState(initialPath)
  const [filter, setFilter] = useState('')
  const [onlyChanged, setOnlyChanged] = useState(false)
  const [mode, setMode] = useState<Mode>('edit')
  const [confirmLatest, setConfirmLatest] = useState(false)
  const files = useMemo(
    () =>
      workspace.data?.files &&
      Array.from(
        new Set([
          ...workspace.data.files,
          ...(extra?.commit === directoryCommit ? (extra?.paths ?? []) : []),
          ...drafts.keys()
        ])
      ),
    [workspace.data, extra, directoryCommit, drafts]
  )
  const selected =
    [selection, selection && `source/${selection}`].find((path) => path && files?.includes(path)) ??
    files?.[0] ??
    ''
  const original = useEditorFile(projectId, runId, base, selected)
  const compareRef = mode === 'latest' ? latestCommit : mode === 'saved' ? saved?.baseCommit : ''
  const comparison = useEditorFile(projectId, runId, compareRef ?? '', selected)
  const term = filter.trim().toLowerCase()
  const filtered = useMemo(
    () => (files ?? []).filter((path) => path.toLowerCase().includes(term)),
    [files, term]
  )
  const visible = onlyChanged ? filtered.filter((path) => drafts.has(path)) : filtered
  const draft = drafts.get(selected)
  const canCompare = Boolean(
    mode === 'draft' || (mode === 'saved' && saved) || (mode === 'latest' && latestCommit)
  )
  const originalText = mode === 'saved' ? comparison.data : original.data
  const modifiedText =
    mode === 'latest'
      ? comparison.data
      : mode === 'draft'
        ? (draft ?? original.data)
        : original.data

  return (
    <section className={styles.editor} aria-label="Web IDE">
      <Modal
        title="改用最新版本作为编辑起点？"
        open={confirmLatest}
        okText="保留草稿并继续"
        cancelText="继续比对"
        onCancel={() => setConfirmLatest(false)}
        onOk={() => {
          continueFromLatest()
          setMode('edit')
          setConfirmLatest(false)
        }}
      >
        <p>保留你的草稿。再次保存时，草稿中的文件会替换最新提交中的对应文件。</p>
      </Modal>
      <header className={styles.toolbar}>
        <MigrationViewTitle
          backLabel="返回迁移结果"
          title="编辑修复结果"
          disabled={save.isPending}
          onBack={onReturn}
          onTitleChange={onTitleChange}
        />
        {base ? (
          <dl className={styles.revision}>
            <dt>编辑基准</dt>
            <dd>
              <code title={base}>{base.slice(0, 8)}</code>
            </dd>
          </dl>
        ) : null}
        <div className={styles.actions}>
          {manualHead ? (
            <Button type="text" href={getAiMigrationManualPatchUrl(runId, manualHead)}>
              下载人工补丁
            </Button>
          ) : null}
          <Button
            type="primary"
            onClick={publish}
            disabled={blocked || !canSave}
            loading={save.isPending}
          >
            保存为修复提交
          </Button>
        </div>
      </header>
      {blocked && (
        <Alert type="warning" title="当前运行暂不可编辑，已保留草稿。恢复可编辑状态后才能保存。" />
      )}
      {save.isError || latestCommit ? (
        <Alert
          type={latestCommit ? 'warning' : 'error'}
          title={
            latestCommit
              ? `起始版本已更新至 ${latestCommit.slice(0, 8)}，草稿已保留。请比对最新版本。`
              : (editorError(save.error)?.message ?? '保存失败，草稿已保留。')
          }
          description={
            <>
              {checked
                ? '已回查运行和项目源码，请核对后再保存。'
                : project.isError || workspace.isError
                  ? '回查失败，草稿已保留。'
                  : '请先回查工作区，避免重复提交。'}{' '}
              <Button size="small" loading={checking} onClick={() => void recheck()}>
                回查工作区
              </Button>
            </>
          }
          action={
            latestCommit ? (
              <Button
                size="small"
                onClick={() => (mode === 'latest' ? setConfirmLatest(true) : setMode('latest'))}
              >
                {mode === 'latest' ? '使用最新版本继续' : '比对最新版本'}
              </Button>
            ) : undefined
          }
        />
      ) : saved && !drafts.size ? (
        <Alert
          type="success"
          description={savedPublicationMessage(saved)}
          title={`已保存人工修复提交 ${saved.commit.slice(0, 8)}`}
          action={
            <Button size="small" onClick={() => setMode('saved')}>
              查看提交差异
            </Button>
          }
        />
      ) : null}
      {workspace.isPending ? (
        <ContentState kind="loading" description="正在读取修复工作区" />
      ) : workspace.isError && !files ? (
        <ContentState
          kind="error"
          description={editorError(workspace.error)?.message ?? '修复工作区读取失败'}
        >
          <Button onClick={() => void workspace.refetch()}>重新读取</Button>
        </ContentState>
      ) : (
        <div className={styles.workbench}>
          <aside className={styles.sidebar} aria-label="源码文件">
            {directoryCommit && (
              <Segmented
                size="small"
                value={directory ? '完整源码' : '变更文件'}
                options={['变更文件', '完整源码']}
                onChange={(value) => setDirectory(value === '完整源码')}
              />
            )}
            {directory && directoryCommit ? (
              <CommitDirectory
                key={directoryCommit}
                projectId={projectId}
                commit={directoryCommit}
                onSelect={(row) => {
                  const path = 'source/' + row.path
                  setExtra({
                    commit: directoryCommit,
                    paths: Array.from(
                      new Set([...(extra?.commit === directoryCommit ? extra.paths : []), path])
                    )
                  })
                  setSelection(path)
                }}
              />
            ) : (
              <SourceDirectory
                heading="变更文件"
                hint={`${files?.length ?? 0} 个文件`}
                compact
                search={{
                  value: filter,
                  onChange: setFilter,
                  onSearch: setFilter
                }}
                actions={
                  <Button
                    type={onlyChanged ? 'default' : 'text'}
                    size="small"
                    aria-pressed={onlyChanged}
                    onClick={() => setOnlyChanged(!onlyChanged)}
                  >
                    待保存 {drafts.size} 个文件
                  </Button>
                }
              >
                {visible.length ? (
                  <SourcePathTree
                    key={`${term}:${onlyChanged}`}
                    paths={visible}
                    flat={Boolean(term)}
                    selectedPath={selected}
                    onSelect={setSelection}
                    renderFileIndicator={(path) =>
                      drafts.has(path) ? (
                        <span className={styles.unsaved} aria-label="未保存">
                          ●
                        </span>
                      ) : null
                    }
                  />
                ) : (
                  <ContentState
                    description={
                      !files?.length
                        ? '暂无变更文件'
                        : onlyChanged && !drafts.size
                          ? '暂无待保存文件'
                          : '没有匹配的文件'
                    }
                    compact
                  />
                )}
              </SourceDirectory>
            )}
          </aside>
          <div className={styles.code}>
            <div className={styles.fileHeader}>
              <code title={selected}>{selected}</code>
              <Segmented<Mode>
                aria-label="源码视图"
                size="small"
                value={mode}
                onChange={setMode}
                options={[
                  { label: '编辑', value: 'edit' },
                  { label: '预览草稿', value: 'draft' },
                  ...(mode === 'saved' ? [{ label: '提交差异', value: 'saved' as const }] : []),
                  ...(mode === 'latest' ? [{ label: '最新版本', value: 'latest' as const }] : [])
                ]}
              />
            </div>
            <div className={styles.codeBody}>
              {!selected ? (
                <ContentState description="当前版本没有可编辑的变更文件" />
              ) : original.isError || (canCompare && compareRef && comparison.isError) ? (
                <ContentState
                  kind="error"
                  description={
                    editorError(original.error ?? comparison.error)?.message ?? '文件内容读取失败'
                  }
                >
                  <Button onClick={() => void (original.isError ? original : comparison).refetch()}>
                    重试
                  </Button>
                </ContentState>
              ) : canCompare && originalText !== undefined && modifiedText !== undefined ? (
                <Suspense fallback={<ContentState kind="loading" description="正在载入差异" />}>
                  <Diff
                    key={`${selected}:${mode}`}
                    height="100%"
                    language={sourceLanguage(selected)}
                    theme="github-light"
                    original={originalText}
                    modified={modifiedText}
                    options={{ automaticLayout: true, readOnly: true, renderSideBySide: false }}
                  />
                </Suspense>
              ) : mode === 'edit' && original.data !== undefined ? (
                <MonacoEditor
                  key={`${base}:${selected}`}
                  ariaLabel="源码编辑器"
                  value={draft ?? original.data}
                  readOnly={save.isPending}
                  language={sourceLanguage(selected)}
                  theme="github-light"
                  onChange={(next) => update(selected, next, original.data!)}
                />
              ) : (
                <ContentState kind="loading" description="正在读取源码" />
              )}
            </div>
          </div>
        </div>
      )}
    </section>
  )
}
