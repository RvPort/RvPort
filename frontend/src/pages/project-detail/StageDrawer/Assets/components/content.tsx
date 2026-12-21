import { Fragment, type ReactNode, useState } from 'react'
import { InboxOutlined } from '@ant-design/icons'
import { Alert, Button, Flex, Form, Input, Segmented, Spin, Upload } from 'antd'
import type { Rule } from 'antd/es/form'

import type {
  ProjectOverviewTask,
  ProjectSourceArtifact,
  UpdateProjectSourceFromGitRequest
} from '@/types/project'
import { formatDateTime } from '@/utils/display'
import { feedback } from '@/utils/feedback'

import StageStartNotice from '../../components/StageStartNotice'
import type { AssetsView, UploadValues } from '../types'

import styles from '../index.module.scss'

const gitRepositoryUrlRules: Rule[] = [
  { required: true, whitespace: true, message: '请输入仓库地址' },
  { max: 2000, message: '仓库地址不能超过 2000 个字符' },
  {
    validator: async (_, value?: string) => {
      const repositoryUrl = value?.trim()
      if (!repositoryUrl || !/^https?:\/\//i.test(repositoryUrl)) return

      let parsedUrl: URL
      try {
        parsedUrl = new URL(repositoryUrl)
      } catch {
        throw new Error('仓库地址格式不正确')
      }
      if (parsedUrl.username || parsedUrl.password) {
        throw new Error('仓库地址中不能包含用户名、密码或 Token，请填写在下方凭据字段中')
      }
    }
  }
]

export function AssetsOverview({
  artifact,
  managed = false,
  gitForm,
  gitSyncInput,
  isEditing,
  isSaving,
  onCancel,
  onGitSubmit,
  onSourceModeChange,
  onUploadSubmit,
  sourceModeLocked,
  sourceMode,
  sourceTask,
  uploadForm
}: {
  artifact?: ProjectSourceArtifact
  managed?: boolean
  gitForm: ReturnType<typeof Form.useForm<UpdateProjectSourceFromGitRequest>>[0]
  gitSyncInput?: { repository?: string; ref: string }
  isEditing: boolean
  isSaving: boolean
  onCancel: () => void
  onGitSubmit: (values: UpdateProjectSourceFromGitRequest) => Promise<unknown>
  onSourceModeChange: (mode: AssetsView) => void
  onUploadSubmit: (values: UploadValues) => Promise<unknown>
  sourceModeLocked: boolean
  sourceMode: AssetsView
  sourceTask?: ProjectOverviewTask
  uploadForm: ReturnType<typeof Form.useForm<UploadValues>>[0]
}) {
  const [submitError, setSubmitError] = useState<string>()
  const importPending = Boolean(
    sourceTask && ['PENDING', 'QUEUED', 'RUNNING'].includes(sourceTask.status)
  )
  const importFailed = Boolean(
    sourceTask && ['FAILED', 'CANCELLED', 'TIMEOUT'].includes(sourceTask.status)
  )
  const awaitingBaseline = sourceTask?.status === 'SUCCEEDED' && !managed && !artifact
  const syncing = importPending || awaitingBaseline
  const syncTitle = awaitingBaseline
    ? '正在读取初始分析基线'
    : sourceTask?.status === 'RUNNING'
      ? '正在同步 Git 源码'
      : '等待同步 Git 源码'
  const gitLabel = managed || artifact ? '从 Git 同步' : '从 Git 导入'
  const handleSubmit = async (submit: () => Promise<unknown>) => {
    setSubmitError(undefined)
    try {
      await submit()
    } catch (error) {
      setSubmitError(error instanceof Error ? error.message : '源码提交失败，请稍后重试')
    }
  }

  const renderFormActions = () => (
    <Fragment>
      {submitError ? (
        <Alert className={styles.submitError} title={submitError} showIcon type="error" />
      ) : null}
      <Flex className={styles.formActions} gap={12} justify="end">
        {artifact ? (
          <Button disabled={isSaving} onClick={onCancel}>
            取消
          </Button>
        ) : null}
        <Button htmlType="submit" loading={isSaving} type="primary">
          {sourceMode === 'upload'
            ? '上传源码'
            : managed || artifact
              ? '同步 Git 源码'
              : '导入 Git 源码'}
        </Button>
      </Flex>
    </Fragment>
  )

  if (managed && !isEditing && !syncing && !importFailed) return null

  return (
    <div className={styles.overview}>
      {syncing ? (
        <div className={styles.syncStatus} role="status">
          <Spin size="small" />
          <div>
            <strong>{syncTitle}</strong>
            {gitSyncInput ? (
              <p>
                {gitSyncInput.repository ? <span>{gitSyncInput.repository} · </span> : null}
                <code>{gitSyncInput.ref}</code>
              </p>
            ) : null}
            <p>
              {managed
                ? '同步期间可以继续查看当前基线和版本历史。'
                : '首次导入成功后会建立分析基线。'}
            </p>
          </div>
        </div>
      ) : null}
      {importFailed ? (
        <Alert
          showIcon
          type="error"
          title={
            sourceTask?.status === 'CANCELLED'
              ? 'Git 同步已取消，可以重新提交。'
              : 'Git 同步未完成，请检查输入后重新提交。'
          }
          description={sourceTask?.message ?? undefined}
        />
      ) : null}
      {!managed && artifact ? (
        <section className={styles.sourceActions}>
          <h3>当前有效源码</h3>
          <ArtifactInfo artifact={artifact} />
        </section>
      ) : null}
      {isEditing && !syncing ? (
        <section aria-label="源码导入表单" className={styles.sourceActions}>
          {managed ? (
            <header>
              <h3>新增源码版本</h3>
              <p>新版本进入历史后，确认最新提交才会切换分析基线。</p>
            </header>
          ) : (
            <StageStartNotice ready title="导入源码" description="首次导入成功后会建立分析基线。" />
          )}
          {sourceModeLocked ? null : (
            <Segmented
              aria-label="导入方式"
              disabled={isSaving}
              options={[
                { label: '上传 ZIP', value: 'upload' },
                { label: gitLabel, value: 'git' }
              ]}
              value={sourceMode}
              onChange={(value) => {
                setSubmitError(undefined)
                onSourceModeChange(value as AssetsView)
              }}
            />
          )}
          {sourceMode === 'upload' ? (
            <Form
              key="upload"
              className={styles.sourceForm}
              disabled={isSaving}
              form={uploadForm}
              layout="vertical"
              onFinish={(values) => void handleSubmit(() => onUploadSubmit(values))}
            >
              <UploadSourceFields />
              {renderFormActions()}
            </Form>
          ) : (
            <Form
              key="git"
              className={`${styles.sourceForm} ${styles.gitForm}`}
              disabled={isSaving}
              form={gitForm}
              layout="vertical"
              onFinish={(values) => void handleSubmit(() => onGitSubmit(values))}
            >
              <GitSourceFields />
              {renderFormActions()}
            </Form>
          )}
        </section>
      ) : null}
    </div>
  )
}

function ArtifactInfo({ artifact }: { artifact: ProjectSourceArtifact }) {
  const sourceValue =
    artifact.type === 'ARCHIVE' ? (
      artifact.fileName
    ) : artifact.repositoryUrl ? (
      <a href={artifact.repositoryUrl} rel="noreferrer" target="_blank">
        {artifact.repositoryUrl}
      </a>
    ) : (
      '-'
    )
  const items: Array<[string, ReactNode]> = [
    ['当前版本', artifact.version],
    ['来源', artifact.type === 'ARCHIVE' ? '源码压缩包' : 'Git 仓库'],
    [artifact.type === 'ARCHIVE' ? '源码包' : '仓库地址', sourceValue ?? '-'],
    ...(artifact.type === 'GIT'
      ? ([
          ['Git 分支', artifact.branch ?? '-'],
          ['Git Commit', artifact.ref ?? '-']
        ] as Array<[string, ReactNode]>)
      : []),
    ['最近更新时间', formatDateTime(artifact.updatedAt)] as [string, ReactNode]
  ]
  return (
    <section className={styles.artifactPanel}>
      {items.map(([label, value]) => (
        <div className={styles.artifactItem} key={label}>
          <span>{label}</span>
          <strong>{value}</strong>
        </div>
      ))}
    </section>
  )
}

const sourceArchiveSuffixes = ['.zip', '.tar.gz', '.tgz', '.tar.xz', '.7z', '.rar', '.gz', '.gzip']

export function UploadSourceFields() {
  return (
    <Form.Item
      label="源码压缩包"
      name="file"
      rules={[{ required: true, message: '请选择源码压缩包' }]}
      valuePropName="fileList"
      getValueFromEvent={(event) => event.fileList}
    >
      <Upload.Dragger
        accept={sourceArchiveSuffixes.join(',')}
        beforeUpload={(file) => {
          if (!sourceArchiveSuffixes.some((suffix) => file.name.toLowerCase().endsWith(suffix))) {
            feedback.error(`不支持此源码包格式，请选择 ${sourceArchiveSuffixes.join('、')}`)
            return Upload.LIST_IGNORE
          }
          return false
        }}
        maxCount={1}
      >
        <p className="ant-upload-drag-icon">
          <InboxOutlined />
        </p>
        <span className={styles.uploadHint}>
          拖拽源码包到此处，或点击选择文件（支持 ZIP、TAR.GZ、TGZ、TAR.XZ、7Z、RAR、GZ、GZIP）
        </span>
      </Upload.Dragger>
    </Form.Item>
  )
}

export function GitSourceFields() {
  return (
    <Fragment>
      <Form.Item label="仓库地址" name="repositoryUrl" rules={gitRepositoryUrlRules}>
        <Input />
      </Form.Item>
      <Form.Item
        label="Ref"
        name="ref"
        rules={[
          { required: true, whitespace: true, message: '请输入分支、Tag 或 Commit' },
          { max: 255, message: 'Ref 不能超过 255 个字符' }
        ]}
      >
        <Input placeholder="main / v1.0.0 / commit SHA" />
      </Form.Item>
      <Form.Item
        label="Git 用户名（可选）"
        name="username"
        rules={[{ max: 255, message: 'Git 用户名不能超过 255 个字符' }]}
      >
        <Input autoComplete="off" />
      </Form.Item>
      <Form.Item label="Access Token（可选）" name="accessToken">
        <Input.Password autoComplete="new-password" />
      </Form.Item>
    </Fragment>
  )
}
