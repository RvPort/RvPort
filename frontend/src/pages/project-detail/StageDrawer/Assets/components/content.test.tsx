import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { Form } from 'antd'
import type { ComponentProps } from 'react'
import { describe, expect, it, vi } from 'vitest'

import type { ProjectSourceArtifact, UpdateProjectSourceFromGitRequest } from '@/types/project'

import type { UploadValues } from '../types'
import { AssetsOverview, UploadSourceFields } from './content'

type OverviewProps = Omit<ComponentProps<typeof AssetsOverview>, 'gitForm' | 'uploadForm'>
function LiveOverview(props: OverviewProps) {
  const [gitForm] = Form.useForm<UpdateProjectSourceFromGitRequest>()
  const [uploadForm] = Form.useForm<UploadValues>()
  return <AssetsOverview {...props} gitForm={gitForm} uploadForm={uploadForm} />
}

const artifact: ProjectSourceArtifact = {
  active: true,
  branch: 'main',
  id: 'source-1',
  ref: '8b3d2a1c85f36b0479fd2868cfc405646b73064f',
  repositoryUrl: 'https://example.com/rvport.git',
  type: 'GIT',
  updatedAt: '2026-08-27T08:00:00Z',
  version: 'source-version-8b3d2a1c85f36b0479fd2868cfc405646b73064f',
  versionNote: ''
}

function OverviewHarness({ currentArtifact }: { currentArtifact?: ProjectSourceArtifact }) {
  const [uploadForm] = Form.useForm<UploadValues>()
  const [gitForm] = Form.useForm<UpdateProjectSourceFromGitRequest>()

  return (
    <AssetsOverview
      artifact={currentArtifact}
      gitForm={gitForm}
      isEditing={false}
      isSaving={false}
      sourceMode="git"
      sourceModeLocked
      uploadForm={uploadForm}
      onCancel={vi.fn()}
      onGitSubmit={async () => undefined}
      onSourceModeChange={vi.fn()}
      onUploadSubmit={async () => undefined}
    />
  )
}

function EditableGitHarness({
  onSubmit,
  isSaving = false
}: {
  onSubmit: () => Promise<void>
  isSaving?: boolean
}) {
  const [uploadForm] = Form.useForm<UploadValues>()
  const [gitForm] = Form.useForm<UpdateProjectSourceFromGitRequest>()

  return (
    <AssetsOverview
      artifact={artifact}
      gitForm={gitForm}
      isEditing
      isSaving={isSaving}
      sourceMode="git"
      sourceModeLocked={false}
      uploadForm={uploadForm}
      onCancel={vi.fn()}
      onGitSubmit={onSubmit}
      onSourceModeChange={vi.fn()}
      onUploadSubmit={async () => undefined}
    />
  )
}

describe('AssetsOverview', () => {
  it('refreshes source metadata and shows only relevant Git task feedback', () => {
    let current = artifact
    let props: OverviewProps = {
      artifact: current,
      isEditing: false,
      isSaving: false,
      sourceMode: 'git',
      sourceModeLocked: false,
      onCancel: vi.fn(),
      onGitSubmit: vi.fn(async () => undefined),
      onUploadSubmit: vi.fn(async () => undefined),
      onSourceModeChange: vi.fn()
    }
    const view = render(<LiveOverview {...props} />)
    const changes: Array<[Partial<ProjectSourceArtifact>, string]> = [
      [{ version: 'v2' }, 'v2'],
      [{ branch: 'dev' }, 'dev'],
      [{ ref: 'commit-next' }, 'commit-next'],
      [{ repositoryUrl: 'https://example.com/next.git' }, 'https://example.com/next.git'],
      [{ updatedAt: '2026-10-28T00:00:00Z' }, '2026-10-28 08:00'],
      [{ type: 'ARCHIVE', fileName: 'source.zip' }, 'source.zip']
    ]
    for (const [patch, expected] of changes) {
      current = { ...current, ...patch }
      props = { ...props, artifact: current }
      view.rerender(<LiveOverview {...props} />)
      expect(screen.getByText(expected)).toBeVisible()
      expect(screen.getByText(current.version)).toBeVisible()
    }
    for (const status of [
      'QUEUED',
      'RUNNING',
      'FAILED',
      'CANCELLED',
      'TIMEOUT',
      'SUCCEEDED'
    ] as const) {
      props = {
        ...props,
        managed: true,
        sourceTask: {
          id: 'import-1',
          type: 'SOURCE_IMPORT',
          status,
          message: '同步失败详情',
          progress: 20
        }
      }
      view.rerender(<LiveOverview {...props} />)
      if (status === 'QUEUED' || status === 'RUNNING') {
        expect(screen.getByRole('status')).toHaveTextContent(
          status === 'QUEUED' ? '等待同步 Git 源码' : '正在同步 Git 源码'
        )
      } else if (status === 'SUCCEEDED') {
        expect(screen.queryByRole('alert')).not.toBeInTheDocument()
        expect(screen.queryByRole('status')).not.toBeInTheDocument()
      } else {
        expect(screen.getByRole('alert')).toHaveTextContent('同步失败详情')
      }
    }
    view.rerender(
      <LiveOverview
        {...props}
        managed={false}
        artifact={{
          ...current,
          type: 'GIT',
          repositoryUrl: undefined,
          branch: undefined,
          ref: undefined
        }}
      />
    )
    expect(screen.queryByRole('link')).not.toBeInTheDocument()
    expect(screen.getAllByText('-')).toHaveLength(3)
  })

  it('handles upload rejection, clears its error when switching mode and uses current submit handlers', async () => {
    const submit = vi.fn().mockRejectedValue('server unavailable')
    let props: OverviewProps = {
      isEditing: true,
      isSaving: false,
      sourceMode: 'upload',
      sourceModeLocked: false,
      onCancel: vi.fn(),
      onGitSubmit: vi.fn(async () => undefined),
      onUploadSubmit: submit,
      onSourceModeChange: vi.fn()
    }
    const view = render(<LiveOverview {...props} />)
    const fileInput = document.querySelector('input[type=file]') as HTMLInputElement
    await userEvent.upload(
      fileInput,
      new File(['source'], 'SOURCE.ZIP', { type: 'application/zip' })
    )
    await userEvent.click(screen.getByRole('button', { name: '上传源码' }))
    expect(await screen.findByText('源码提交失败，请稍后重试')).toBeVisible()
    expect(submit).toHaveBeenCalledWith(
      expect.objectContaining({ file: [expect.objectContaining({ name: 'SOURCE.ZIP' })] })
    )
    await userEvent.click(screen.getByText('从 Git 导入'))
    expect(props.onSourceModeChange).toHaveBeenCalledWith('git')
    expect(screen.queryByText('源码提交失败，请稍后重试')).not.toBeInTheDocument()
    props = { ...props, sourceMode: 'git', sourceModeLocked: true }
    view.rerender(<LiveOverview {...props} />)
    expect(screen.getByRole('button', { name: '导入 Git 源码' })).toBeVisible()
    expect(screen.queryByRole('radio')).not.toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('仓库地址'), 'https://')
    await userEvent.type(screen.getByLabelText('Ref'), 'dev')
    await userEvent.click(screen.getByRole('button', { name: '导入 Git 源码' }))
    expect(await screen.findByText('仓库地址格式不正确')).toBeVisible()
    expect(props.onGitSubmit).not.toHaveBeenCalled()
  })
  it('locks source inputs, source mode and cancel while submitting, and unlocks when settled', () => {
    const onSubmit = vi.fn(async () => undefined)
    const { rerender } = render(<EditableGitHarness isSaving onSubmit={onSubmit} />)
    expect(screen.getByLabelText('仓库地址')).toBeDisabled()
    expect(screen.getByLabelText('Ref')).toBeDisabled()
    expect(screen.getByRole('button', { name: /取\s*消/ })).toBeDisabled()
    for (const option of screen.getAllByRole('radio')) expect(option).toBeDisabled()
    rerender(<EditableGitHarness onSubmit={onSubmit} />)
    expect(screen.getByLabelText('仓库地址')).toBeEnabled()
    expect(screen.getByRole('button', { name: /取\s*消/ })).toBeEnabled()
  })
  it('presents the active Git source as the source used by subsequent stages', () => {
    render(<OverviewHarness currentArtifact={artifact} />)

    expect(screen.getByText('当前有效源码')).toBeInTheDocument()
    expect(screen.getByText('当前版本')).toBeInTheDocument()
    expect(screen.getByText(artifact.version)).toBeVisible()
    expect(screen.getByRole('link', { name: artifact.repositoryUrl! })).toHaveAttribute(
      'href',
      artifact.repositoryUrl
    )
    expect(screen.getByText('Git 分支')).toBeInTheDocument()
    expect(screen.getByText('Git Commit')).toBeInTheDocument()
    expect(screen.getByText(artifact.ref!)).toBeVisible()
  })

  it('keeps a single first-import region through submission and waiting for the server baseline', () => {
    const props: OverviewProps = {
      isEditing: true,
      isSaving: false,
      sourceMode: 'upload',
      sourceModeLocked: false,
      onCancel: vi.fn(),
      onGitSubmit: vi.fn(),
      onUploadSubmit: vi.fn(),
      onSourceModeChange: vi.fn()
    }
    const view = render(<LiveOverview {...props} />)
    expect(screen.getAllByText('首次导入成功后会建立分析基线。')).toHaveLength(1)
    expect(screen.getByRole('heading', { name: '导入源码' })).toBeVisible()
    expect(screen.getByRole('button', { name: '上传源码' })).toBeVisible()

    const task = {
      id: 'sync',
      type: 'SOURCE_GIT_SYNC',
      status: 'SUCCEEDED',
      message: null,
      progress: 100
    } as const
    view.rerender(<LiveOverview {...props} sourceTask={task} />)
    expect(screen.getByRole('status')).toHaveTextContent('正在读取初始分析基线')
    expect(screen.queryByRole('region', { name: '源码导入表单' })).not.toBeInTheDocument()

    view.rerender(
      <LiveOverview {...props} managed artifact={artifact} isEditing={false} sourceTask={task} />
    )
    expect(screen.queryByRole('status')).not.toBeInTheDocument()
  })

  it('rejects credentials embedded in an HTTP repository URL before submitting', async () => {
    const onSubmit = vi.fn(async () => undefined)
    const user = userEvent.setup()
    render(<EditableGitHarness onSubmit={onSubmit} />)

    await user.type(screen.getByLabelText('仓库地址'), 'https://user:token@example.com/repo.git')
    await user.type(screen.getByLabelText('Ref'), 'main')
    await user.click(screen.getByRole('button', { name: '同步 Git 源码' }))

    await waitFor(() => {
      expect(
        screen.getByText('仓库地址中不能包含用户名、密码或 Token，请填写在下方凭据字段中')
      ).toBeVisible()
    })
    expect(onSubmit).not.toHaveBeenCalled()
  })

  it('contains a rejected submit promise after the request layer reports it', async () => {
    const onSubmit = vi.fn().mockRejectedValue(new Error('request failed'))
    const user = userEvent.setup()
    render(<EditableGitHarness onSubmit={onSubmit} />)

    await user.type(screen.getByLabelText('仓库地址'), 'https://example.com/repo.git')
    await user.type(screen.getByLabelText('Ref'), 'main')
    await user.click(screen.getByRole('button', { name: '同步 Git 源码' }))

    expect(onSubmit).toHaveBeenCalledOnce()
    expect(await screen.findByText('request failed')).toBeVisible()
  })
})

describe('source archive selection', () => {
  it.each(['ZIP', 'tar.gz', 'TGZ', 'tar.xz', '7z', 'rar', 'gz', 'gzip'])(
    'accepts backend-supported %s archives',
    async (suffix) => {
      const { container } = render(
        <Form>
          <UploadSourceFields />
        </Form>
      )
      const file = new File(['archive'], 'source.' + suffix)
      await userEvent
        .setup({ applyAccept: false })
        .upload(container.querySelector('input[type="file"]')!, file)
      expect(await screen.findByText(file.name)).toBeInTheDocument()
    }
  )
  it.each(['exe', 'tar', 'tar.bz2', 'zip.exe'])('rejects unsupported %s files', async (suffix) => {
    const { container } = render(
      <Form>
        <UploadSourceFields />
      </Form>
    )
    const file = new File(['archive'], 'source.' + suffix)
    await userEvent
      .setup({ applyAccept: false })
      .upload(container.querySelector('input[type="file"]')!, file)
    expect(screen.queryByText(file.name)).not.toBeInTheDocument()
  })
})
