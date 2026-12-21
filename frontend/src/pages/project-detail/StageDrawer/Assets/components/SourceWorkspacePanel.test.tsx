import { screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import { renderWithStrictQueryClient as renderWithQueryClient } from '@/test/strict-mode-utils'
import type { SourceCommit, SourceWorkspace } from '@/types/project/source-workspace'

import { uninitializedWorkspace } from '../workspace.fixtures'
import { SourceWorkspacePanel } from './SourceWorkspacePanel'

const api = vi.hoisted(() => ({
  listSourceCommits: vi.fn(),
  listSourceDiffFiles: vi.fn(),
  getSourceDiffContent: vi.fn(),
  confirmSourceBaseline: vi.fn(),
  initializeSourceWorkspace: vi.fn(),
  resumeSourceAnalysis: vi.fn(),
  getSourceAnalysisChain: vi.fn()
}))
vi.mock('@/api/project/source-workspace', () => api)
vi.mock('@/utils/feedback', () => ({ feedback: { success: vi.fn(), error: vi.fn() } }))

const base = 'a'.repeat(40)
const head = 'b'.repeat(40)
const pending: SourceWorkspace = {
  ...uninitializedWorkspace,
  state: 'BASELINE_PENDING',
  workspaceVersion: 4,
  initialCommit: base,
  baselineCommit: base,
  headCommit: head,
  pendingCommitCount: 1,
  canConfirmBaseline: true,
  reason: '确认最新提交后可启动分析'
}
const initialCommit: SourceCommit = {
  commit: base,
  parentCommit: null,
  revisionId: 'revision-1',
  sequence: 1,
  origin: 'IMPORT',
  summary: '导入原始源码',
  createdAt: '2026-11-30T11:00:00Z',
  isInitial: true,
  isBaseline: true,
  isHead: false
}
const latestCommit: SourceCommit = {
  ...initialCommit,
  commit: head,
  parentCommit: base,
  revisionId: 'revision-2',
  sequence: 2,
  origin: 'AI_REPAIR',
  summary: '修复编译问题',
  isInitial: false,
  isBaseline: false,
  isHead: true
}
const modified = {
  diffFileKey: 'file-1',
  oldPath: 'CMakeLists.txt',
  newPath: 'CMakeLists.txt',
  changeType: 'MODIFIED',
  contentAvailable: true,
  binary: false
}
const binary = {
  ...modified,
  diffFileKey: 'file-2',
  oldPath: null,
  newPath: 'logo.bin',
  changeType: 'ADDED',
  contentAvailable: false,
  binary: true
}

function Panel({
  workspace = pending,
  editingSource,
  revisionId
}: {
  editingSource?: boolean
  workspace?: SourceWorkspace
  revisionId?: string
}) {
  return (
    <SourceWorkspacePanel
      projectId="project-1"
      workspace={workspace}
      editingSource={editingSource}
      revisionId={revisionId}
      visible
    >
      <div />
    </SourceWorkspacePanel>
  )
}

beforeEach(() => {
  vi.resetAllMocks()
  api.listSourceCommits.mockImplementation(async (_: string, cursor: string | null) => ({
    items: cursor ? [initialCommit] : [latestCommit],
    nextCursor: cursor ? null : 'older',
    snapshotSequence: 2,
    workspaceVersion: 4,
    headCommit: head,
    baselineCommit: base
  }))
  api.listSourceDiffFiles.mockResolvedValue({
    items: [modified, binary],
    total: 2,
    nextCursor: null
  })
  api.getSourceDiffContent.mockResolvedValue({
    ...modified,
    lines: [
      { hunk: 1, kind: 'DELETED', oldLine: 11, newLine: null, text: 'set(ARCH x86)' },
      { hunk: 1, kind: 'ADDED', oldLine: null, newLine: 11, text: 'set(ARCH riscv64)' }
    ],
    nextCursor: null
  })
  api.confirmSourceBaseline.mockResolvedValue({ confirmationId: 'confirmation-1', chainId: null })
})

describe('source workspace drawer', () => {
  it('distinguishes a file without text changes from the version change count and opens the next file', async () => {
    const noText = {
      ...modified,
      diffFileKey: 'no-text',
      newPath: '.gitignore',
      oldPath: '.gitignore'
    }
    api.listSourceDiffFiles.mockResolvedValue({
      items: [noText, modified],
      total: 2,
      nextCursor: null
    })
    api.getSourceDiffContent.mockImplementation(async (_, __, fileKey) => ({
      ...(fileKey === 'no-text' ? noText : modified),
      lines:
        fileKey === 'no-text'
          ? []
          : [
              { hunk: 1, kind: 'ADDED', oldLine: null, newLine: 2, text: 'first change' },
              { hunk: 2, kind: 'ADDED', oldLine: null, newLine: 7, text: 'another change' }
            ],
      nextCursor: null
    }))
    renderWithQueryClient(<Panel />)
    const preview = await screen.findByRole('region', { name: '选中文件差异' })
    expect(await within(preview).findByText('此文件无文本行改动')).toBeVisible()
    expect(screen.getByText(/2 个变更文件/)).toBeVisible()
    await userEvent.click(within(preview).getByRole('button', { name: '下一个文件' }))
    expect(await within(preview).findByText('another change')).toBeVisible()
    expect(within(preview).getByText('变更块 2')).toBeVisible()
    expect(within(preview).getByRole('button', { name: '下一个文件' })).toBeDisabled()
    expect(screen.getByRole('button', { name: '修改 CMakeLists.txt' })).toHaveAttribute(
      'aria-current',
      'true'
    )
  })

  it('loads a fixed parent pair before its row is paged in and preserves the baseline while browsing', async () => {
    const user = userEvent.setup()
    const view = renderWithQueryClient(<Panel />)
    expect(await screen.findByText('set(ARCH riscv64)')).toBeVisible()
    expect(api.listSourceDiffFiles).toHaveBeenCalledWith(
      'project-1',
      { baseCommit: base, targetCommit: head },
      null,
      expect.any(AbortSignal)
    )
    expect(screen.getByText('1 个提交待确认')).toBeVisible()
    await user.click(screen.getByRole('button', { name: /logo\.bin/ }))
    expect(await screen.findByText('二进制文件，无法显示文本差异')).toBeVisible()
    expect(api.getSourceDiffContent.mock.calls.map(([, , file]) => file)).not.toContain('file-2')

    await user.click(screen.getByRole('button', { name: '加载更早提交' }))
    await user.click(await screen.findByRole('button', { name: /导入原始源码/ }))
    expect(screen.getByText('首次导入，无上一版可对比。')).toBeVisible()
    view.rerender(<Panel editingSource />)
    expect(screen.queryByRole('region', { name: '版本历史' })).toBeNull()
    view.rerender(<Panel />)
    expect(screen.getByText('首次导入，无上一版可对比。')).toBeVisible()
    expect(screen.getByText('当前基线')).toBeVisible()
    expect(api.listSourceDiffFiles.mock.calls.every(([, pair]) => pair.targetCommit === head)).toBe(
      true
    )
    expect(api.confirmSourceBaseline).not.toHaveBeenCalled()
  })

  it('keeps the selected diff in the preview when browsing a long, paginated file list', async () => {
    const user = userEvent.setup()
    const files = Array.from({ length: 45 }, (_, index) => ({
      ...modified,
      diffFileKey: `changed-${index + 1}`,
      newPath: `src/native/changed-${index + 1}.c`
    }))
    api.listSourceDiffFiles.mockImplementation(async (_, __, cursor) => ({
      items: cursor ? files.slice(40) : files.slice(0, 40),
      total: files.length,
      nextCursor: cursor ? null : 'more-files'
    }))
    api.getSourceDiffContent.mockImplementation(async (_, __, fileKey) => ({
      ...modified,
      lines: [{ hunk: 1, kind: 'ADDED', oldLine: null, newLine: 1, text: `diff for ${fileKey}` }],
      nextCursor: null
    }))

    renderWithQueryClient(<Panel />)
    const preview = within(await screen.findByRole('region', { name: '选中文件差异' }))
    expect(await preview.findByText('diff for changed-1')).toBeVisible()
    const directory = within(screen.getByRole('navigation', { name: '变更文件' }))
    const folder = directory.getByRole('button', { name: 'src/native' })
    expect(folder).toHaveAttribute('aria-expanded', 'true')
    await user.click(folder)
    expect(directory.queryByRole('button', { name: /changed-1\.c/ })).not.toBeInTheDocument()
    expect(preview.getByText('diff for changed-1')).toBeVisible()
    await user.click(folder)
    await user.click(screen.getByRole('button', { name: '加载更多文件' }))
    expect(preview.getByText('diff for changed-1')).toBeVisible()
    const lastFile = await directory.findByRole('button', { name: /src\/native\/changed-45\.c/ })
    await user.click(lastFile)
    expect(lastFile).toHaveAttribute('aria-current', 'true')
    expect(preview.getByRole('heading', { name: 'src/native/changed-45.c' })).toBeVisible()
    expect(await preview.findByText('diff for changed-45')).toBeVisible()
  })

  it('confirms the latest commit rather than the selected history row and transmits the chosen mode', async () => {
    const user = userEvent.setup()
    renderWithQueryClient(<Panel />)
    await user.click(await screen.findByRole('button', { name: '加载更早提交' }))
    await user.click(await screen.findByRole('button', { name: /导入原始源码/ }))
    await user.click(screen.getByRole('button', { name: '确认最新提交为基线' }))
    const dialog = await screen.findByRole('dialog')
    expect(within(dialog).getByRole('radio', { name: '仅确认基线' })).toBeChecked()
    await user.click(
      within(dialog).getByRole('radio', { name: '执行知识库扫描并生成 AI 增强报告' })
    )
    await user.click(within(dialog).getByRole('button', { name: '确认基线' }))
    await waitFor(() =>
      expect(api.confirmSourceBaseline).toHaveBeenCalledWith(
        'project-1',
        {
          expectedHeadCommit: head,
          expectedBaselineCommit: base,
          expectedWorkspaceVersion: 4,
          afterConfirm: 'KB_AI_ENHANCED'
        },
        expect.any(String)
      )
    )
  })

  it('reuses the operation key after an unknown result and reloads after a workspace conflict', async () => {
    api.confirmSourceBaseline.mockRejectedValueOnce(new Error('network disconnected'))
    api.confirmSourceBaseline.mockRejectedValueOnce({
      isAxiosError: true,
      response: { data: { error: { code: 'SOURCE_WORKSPACE_CHANGED' } } }
    })
    const user = userEvent.setup()
    renderWithQueryClient(<Panel />)
    await user.click(screen.getByRole('button', { name: '确认最新提交为基线' }))
    const dialog = await screen.findByRole('dialog')
    await user.click(within(dialog).getByRole('button', { name: '确认基线' }))
    expect(await within(dialog).findByText('操作未完成，请重试。')).toBeInTheDocument()
    const retry = within(dialog).getByRole('button', { name: '确认基线' })
    await waitFor(() => expect(retry).toBeEnabled())
    await user.click(retry)
    expect(await screen.findByText('源码状态已变化，请核对最新版本后再操作。')).toBeVisible()
    const keys = api.confirmSourceBaseline.mock.calls.map(([, , key]) => key)
    expect(keys).toEqual([keys[0], keys[0]])
  })

  it('requires an explicit initialization for an existing fixed revision', async () => {
    const user = userEvent.setup()
    api.initializeSourceWorkspace.mockResolvedValue({})
    renderWithQueryClient(<Panel workspace={uninitializedWorkspace} revisionId="revision-old" />)
    expect(api.listSourceCommits).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: '初始化源码基线' }))
    await user.click(
      within(await screen.findByRole('dialog')).getByRole('button', { name: /初\s*始\s*化/ })
    )
    await waitFor(() =>
      expect(api.initializeSourceWorkspace).toHaveBeenCalledWith(
        'project-1',
        'revision-old',
        expect.any(String)
      )
    )
  })

  it('keeps browsing available when recovery blocks confirmation', async () => {
    renderWithQueryClient(
      <Panel
        workspace={{
          ...pending,
          state: 'RECOVERY_REQUIRED',
          canConfirmBaseline: false,
          reason: '源码发布尚需恢复'
        }}
      />
    )
    expect(screen.getByText('源码发布尚需恢复')).toBeVisible()
    expect(screen.queryByRole('button', { name: '确认最新提交为基线' })).not.toBeInTheDocument()
    expect(await screen.findByText('set(ARCH riscv64)')).toBeVisible()
  })
})

it.each([true, false])(
  'uses server resume permission %s, step log and current chain version',
  async (canResume) => {
    const chain = {
      chainId: 'analysis',
      status: 'FAILED' as const,
      canResume,
      version: 7,
      steps: [{ step: 'KB', taskId: 'scan', status: 'FAILED' }],
      message: '扫描中断'
    }
    api.getSourceAnalysisChain.mockResolvedValue(chain)
    const resumed = { ...chain, status: 'KB_RUNNING', canResume: false, version: 8, message: null }
    api.resumeSourceAnalysis.mockImplementation(async () => {
      api.getSourceAnalysisChain.mockResolvedValue(resumed)
      return resumed
    })
    renderWithQueryClient(<Panel workspace={{ ...pending, analysisChain: chain }} />)
    expect(await screen.findByText('扫描中断')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: '查看完整日志' })).toHaveAttribute(
      'href',
      '/projects/project-1/tasks/scan/logs'
    )
    if (!canResume) {
      expect(screen.queryByRole('button', { name: '继续分析' })).toBeNull()
      return
    }
    await userEvent.click(screen.getByRole('button', { name: '继续分析' }))
    await screen.findByText('知识库扫描进行中')
    expect(api.resumeSourceAnalysis).toHaveBeenCalledExactlyOnceWith(
      'project-1',
      'analysis',
      7,
      expect.any(String)
    )
  }
)
