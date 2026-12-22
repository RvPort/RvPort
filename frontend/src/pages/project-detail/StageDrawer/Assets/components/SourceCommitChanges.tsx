import { Fragment, useState } from 'react'
import { useInfiniteQuery } from '@tanstack/react-query'
import { Button, Segmented } from 'antd'

import { getSourceDiffContent, listSourceDiffFiles } from '@/api/project/source-workspace'
import ContentState from '@/components/ContentState'
import type {
  SourceCommit,
  SourceCommitPair,
  SourceDiffFile
} from '@/types/project/source-workspace'

import SourceDirectory from '../../../components/SourceDirectory'
import SourcePathTree from '../../../components/SourceDirectory/SourcePathTree'
import { sourceWorkspaceQueryKeys } from '../../../sourceWorkspaceQueryKeys'
import { splitDiff } from './splitDiff'

import styles from '../workspace.module.scss'

const changeLabels = { ADDED: '新增', MODIFIED: '修改', DELETED: '删除', RENAMED: '重命名' }
const changeMarkers = { ADDED: 'A', MODIFIED: 'M', DELETED: 'D', RENAMED: 'R' }
const lineMarkers = { ADDED: '+', DELETED: '−', CONTEXT: ' ' }

function changePath(file: SourceDiffFile) {
  return file.changeType === 'RENAMED'
    ? `${file.oldPath} → ${file.newPath}`
    : (file.newPath ?? file.oldPath)
}

function unavailable(file: SourceDiffFile) {
  if (file.binary || file.reasonCode === 'BINARY_FILE') return '二进制文件，无法显示文本差异'
  if (file.reasonCode === 'INVALID_UTF8') return '文件无法按 UTF-8 读取'
  if (file.reasonCode?.includes('TOO_LARGE')) return '差异超出可显示的大小限制'
  if (file.reasonCode === 'SOURCE_DIFF_BUDGET_EXCEEDED') return '差异读取超出资源限制'
  return '此文件的差异正文暂不可用'
}

function SourceFileDiff({
  projectId,
  pair,
  file,
  visible
}: {
  projectId: string
  pair: SourceCommitPair
  file: SourceDiffFile
  visible: boolean
}) {
  // 列表也有整页资源上限，选中后允许对这个文件独立查询。
  const [split, setSplit] = useState(false)
  const canRead = file.contentAvailable || file.reasonCode === 'SOURCE_DIFF_BUDGET_EXCEEDED'
  const query = useInfiniteQuery({
    queryKey: sourceWorkspaceQueryKeys.diffContent(projectId, pair, file.diffFileKey),
    queryFn: ({ pageParam, signal }) =>
      getSourceDiffContent(projectId, pair, file.diffFileKey, pageParam, signal),
    enabled: visible && canRead,
    initialPageParam: null as string | null,
    getNextPageParam: (page) => page.nextCursor ?? undefined
  })
  const pages = query.data?.pages ?? []
  const firstUnavailable = pages.find((page) => !page.contentAvailable)
  const lines = pages.flatMap((page) => page.lines)

  const rows = split ? splitDiff(lines) : []
  if (!canRead)
    return (
      <p className={styles.diffNotice} role="status">
        {unavailable(file)}
      </p>
    )
  if (query.isPending) return <ContentState compact kind="loading" description="正在读取代码差异" />

  return (
    <div className={styles.diff}>
      {lines.length > 0 && (
        <div>
          <Segmented
            size="small"
            options={['单列', '并排']}
            value={split ? '并排' : '单列'}
            onChange={(value) => setSplit(value === '并排')}
          />
        </div>
      )}
      {pages.some((page) => page.truncated) && !query.hasNextPage && (
        <p role="status">差异内容已截断，仅显示可读取部分。</p>
      )}
      {lines.length ? (
        <div aria-label="代码差异" className={styles.diffBody} role="region" tabIndex={0}>
          {split ? (
            <div className={styles.splitDiff}>
              {rows.map(({ before, after, hunk }, index) => (
                <Fragment key={index}>
                  {hunk !== rows[index - 1]?.hunk && (
                    <div className={styles.hunkLabel}>变更块 {hunk}</div>
                  )}
                  <code data-removed={before?.kind === 'DELETED'}>
                    {before && (
                      <>
                        {before.oldLine} {before.text}
                      </>
                    )}
                  </code>
                  <code data-added={after?.kind === 'ADDED'}>
                    {after && (
                      <>
                        {after.newLine} {after.text}
                      </>
                    )}
                  </code>
                </Fragment>
              ))}
            </div>
          ) : (
            lines.map((line, index) => (
              <Fragment key={`${line.hunk}:${line.oldLine}:${line.newLine}`}>
                {line.hunk !== lines[index - 1]?.hunk ? (
                  <div className={styles.hunkLabel}>变更块 {line.hunk}</div>
                ) : null}
                <div className={styles.diffLine} data-kind={line.kind}>
                  <span>{line.oldLine}</span>
                  <span>{line.newLine}</span>
                  <span aria-label={line.kind === 'CONTEXT' ? '上下文' : changeLabels[line.kind]}>
                    {lineMarkers[line.kind]}
                  </span>
                  <code>{line.text}</code>
                </div>
              </Fragment>
            ))
          )}
        </div>
      ) : null}
      {firstUnavailable ? (
        <p className={styles.diffNotice} role="status">
          {unavailable(firstUnavailable)}
        </p>
      ) : null}
      {query.isError ? (
        <ContentState compact kind="error" description="代码差异读取失败">
          <Button
            size="small"
            onClick={() =>
              void (query.isFetchNextPageError ? query.fetchNextPage() : query.refetch())
            }
          >
            重试
          </Button>
        </ContentState>
      ) : null}
      {!lines.length && !firstUnavailable && query.isSuccess && !query.hasNextPage ? (
        <p className={styles.diffNotice} role="status">
          此文件无文本行改动
        </p>
      ) : null}
      {query.hasNextPage && !query.isFetchNextPageError ? (
        <Button
          size="small"
          loading={query.isFetchingNextPage}
          onClick={() => void query.fetchNextPage()}
        >
          加载更多差异行
        </Button>
      ) : null}
    </div>
  )
}

function SourceDiffFiles({
  projectId,
  pair,
  baseSequence,
  targetSequence,
  visible
}: {
  projectId: string
  pair: SourceCommitPair
  baseSequence?: number
  targetSequence: number
  visible: boolean
}) {
  const [fileKey, selectFile] = useState<string>()
  const query = useInfiniteQuery({
    queryKey: sourceWorkspaceQueryKeys.diff(projectId, pair),
    queryFn: ({ pageParam, signal }) => listSourceDiffFiles(projectId, pair, pageParam, signal),
    enabled: visible,
    initialPageParam: null as string | null,
    getNextPageParam: (page) => page.nextCursor ?? undefined
  })
  const files = query.data?.pages.flatMap((page) => page.items) ?? []
  const selectedIndex = Math.max(
    0,
    files.findIndex((file) => file.diffFileKey === fileKey)
  )
  const selected = files[selectedIndex]
  const next = files[selectedIndex + 1]
  const count = query.data?.pages[0]?.total
  const filesByPath = new Map<string, SourceDiffFile>()
  for (const file of files) {
    const path = file.newPath ?? file.oldPath
    if (path) filesByPath.set(path, file)
  }
  const loadMoreFiles =
    query.hasNextPage && !query.isFetchNextPageError ? (
      <Button
        size="small"
        type="text"
        loading={query.isFetchingNextPage}
        onClick={() => void query.fetchNextPage()}
      >
        加载更多文件
      </Button>
    ) : null
  return (
    <div className={styles.changes}>
      <div className={styles.heading}>
        <h4>代码变更</h4>
        <span className={styles.meta}>
          <code title={pair.baseCommit}>
            {baseSequence ? `v${baseSequence}` : pair.baseCommit.slice(0, 7)}
          </code>{' '}
          →<code title={pair.targetCommit}>v{targetSequence}</code>
          {count !== undefined ? `· ${count} 个变更文件` : null}
        </span>
      </div>
      {query.isPending && visible ? (
        <ContentState compact kind="loading" description="正在读取变更文件" />
      ) : null}
      {query.isError ? (
        <ContentState compact kind="error" description="变更文件读取失败">
          <Button
            size="small"
            onClick={() =>
              void (query.isFetchNextPageError ? query.fetchNextPage() : query.refetch())
            }
          >
            重试
          </Button>
        </ContentState>
      ) : null}
      {query.isSuccess && files.length === 0 && !query.hasNextPage ? (
        <p role="status">无文件变更</p>
      ) : null}
      {selected ? (
        <div className={styles.diffLayout}>
          <SourceDirectory heading="变更文件" label="变更文件" compact>
            <SourcePathTree
              compactFolders
              defaultExpanded
              paths={Array.from(filesByPath.keys())}
              selectedPath={selected.newPath ?? selected.oldPath ?? undefined}
              extraRow={loadMoreFiles ? <li>{loadMoreFiles}</li> : undefined}
              onSelect={(path) => selectFile(filesByPath.get(path)?.diffFileKey)}
              fileLabel={(path) => {
                const file = filesByPath.get(path)
                return file ? `${changeLabels[file.changeType]} ${changePath(file)}` : undefined
              }}
              renderFileIndicator={(path) => {
                const file = filesByPath.get(path)
                return file ? (
                  <span aria-hidden className={styles.changeType} data-change={file.changeType}>
                    {changeMarkers[file.changeType]}
                  </span>
                ) : null
              }}
            />
          </SourceDirectory>
          <section className={styles.preview} aria-label="选中文件差异">
            <header className={styles.previewHeader}>
              <h5 className={styles.previewTitle}>
                <code>{changePath(selected)}</code>
              </h5>
              <Button
                disabled={!next}
                size="small"
                type="text"
                onClick={() => selectFile(next?.diffFileKey)}
              >
                下一个文件
              </Button>
            </header>
            <SourceFileDiff
              key={selected.diffFileKey}
              pair={pair}
              file={selected}
              projectId={projectId}
              visible={visible}
            />
          </section>
        </div>
      ) : (
        loadMoreFiles
      )}
    </div>
  )
}

export function SourceCommitChanges({
  projectId,
  commit,
  parentSequence,
  visible
}: {
  projectId: string
  commit: SourceCommit
  parentSequence?: number
  visible: boolean
}) {
  if (!commit.parentCommit) {
    return <p className={styles.initialNote}>首次导入，无上一版可对比。</p>
  }
  return (
    <SourceDiffFiles
      projectId={projectId}
      pair={{ baseCommit: commit.parentCommit, targetCommit: commit.commit }}
      baseSequence={parentSequence}
      targetSequence={commit.sequence}
      visible={visible}
    />
  )
}
