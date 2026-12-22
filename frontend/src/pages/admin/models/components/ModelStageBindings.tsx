import { Fragment } from 'react'
import { EditOutlined } from '@ant-design/icons'
import { Alert, Button, Flex, Form, Select, Skeleton } from 'antd'

import {
  getStageStatus,
  migrationProfileProtocolHint,
  modelStages,
  supportsStageProfile
} from '../presentation'
import type { BindingFormValues } from '../types'
import type { useModelProfiles } from '../useModelProfiles'

import styles from '../index.module.scss'

export default function ModelStageBindings({
  model,
  projectId
}: {
  model: ReturnType<typeof useModelProfiles>
  projectId?: string | null
}) {
  const {
    assignmentsQuery,
    assignments,
    modelProfilesStateQuery,
    agentRuntimesQuery,
    editingStage,
    setEditingStage,
    bindingMutation
  } = model
  const profiles = modelProfilesStateQuery.data?.items ?? []
  const runtimes = agentRuntimesQuery.data ?? []
  return (
    <Fragment>
      {assignmentsQuery.isLoading ||
      modelProfilesStateQuery.isLoading ||
      agentRuntimesQuery.isLoading ? (
        <Skeleton active paragraph={{ rows: 3 }} />
      ) : assignmentsQuery.isError ||
        modelProfilesStateQuery.isError ||
        agentRuntimesQuery.isError ? (
        <Alert
          action={
            <Button
              type="link"
              onClick={() =>
                void Promise.all([
                  assignmentsQuery.refetch(),
                  modelProfilesStateQuery.refetch(),
                  agentRuntimesQuery.refetch()
                ])
              }
            >
              重试
            </Button>
          }
          className={styles.bindingError}
          title="无法加载模型绑定或可用选项"
          showIcon
          type="error"
        />
      ) : (
        <div className={styles.bindingList}>
          {modelStages.map((stagePresentation) => {
            const assignment = assignments.get(stagePresentation.stage)
            const currentProfile = profiles.find(
              (profile) => profile.id === assignment?.modelProfileId
            )
            const stageStatus = getStageStatus(stagePresentation, assignment, currentProfile)
            const isEditing = editingStage === stagePresentation.stage
            const hasBinding = Boolean(assignment?.modelProfile && assignment.agentRuntimeId)
            const isMigration = stagePresentation.stage === 'AI_MIGRATION'

            return (
              <section
                aria-labelledby={`${stagePresentation.stage}-title`}
                className={styles.bindingSection}
                id={isMigration ? 'migration-repair-model' : undefined}
                key={stagePresentation.stage}
              >
                <div className={styles.bindingHeader}>
                  <div className={styles.bindingOverview}>
                    <h2 className={styles.sectionTitle} id={`${stagePresentation.stage}-title`}>
                      {stagePresentation.title}
                    </h2>
                    <div
                      aria-live="polite"
                      className={`${styles.bindingHint} ${stageStatus.className}`}
                      role="status"
                    >
                      {stageStatus.text}
                    </div>
                  </div>
                  <Flex className={styles.bindingActions} gap={4} justify="flex-end">
                    {isEditing ? (
                      <Fragment>
                        <Button
                          disabled={bindingMutation.isPending}
                          onClick={() => setEditingStage(null)}
                        >
                          取消
                        </Button>
                        <Button
                          form={`model-stage-form-${stagePresentation.stage}`}
                          htmlType="submit"
                          disabled={bindingMutation.isPending}
                          loading={
                            bindingMutation.isPending &&
                            bindingMutation.variables?.stage === stagePresentation.stage
                          }
                          type="primary"
                        >
                          保存
                        </Button>
                      </Fragment>
                    ) : (
                      <Button
                        icon={<EditOutlined />}
                        type={hasBinding ? 'text' : 'primary'}
                        disabled={bindingMutation.isPending}
                        onClick={() => setEditingStage(stagePresentation.stage)}
                      >
                        {hasBinding ? '修改' : '立即配置'}
                      </Button>
                    )}
                  </Flex>
                </div>
                <div className={styles.bindingPanel}>
                  <Form<BindingFormValues>
                    className={styles.bindingControl}
                    id={`model-stage-form-${stagePresentation.stage}`}
                    initialValues={{
                      agentRuntimeId: assignment?.agentRuntimeId ?? undefined,
                      modelProfileId: assignment?.modelProfileId ?? undefined
                    }}
                    key={`${stagePresentation.stage}:${assignment?.modelProfileId ?? ''}:${assignment?.agentRuntimeId ?? ''}:${isEditing ? 'edit' : 'readonly'}`}
                    disabled={bindingMutation.isPending}
                    layout="vertical"
                    onFinish={(values) => {
                      bindingMutation.mutate({ ...values, stage: stagePresentation.stage })
                    }}
                  >
                    <Form.Item
                      className={styles.bindingFormItem}
                      label="模型 Profile"
                      name="modelProfileId"
                      rules={[
                        { required: true, message: '请选择模型 Profile' },
                        ...(isMigration
                          ? [
                              {
                                validator: async (_rule: unknown, id?: string) => {
                                  if (
                                    id &&
                                    !profiles.some(
                                      (profile) =>
                                        profile.id === id &&
                                        profile.enabled &&
                                        supportsStageProfile(stagePresentation.stage, profile)
                                    )
                                  ) {
                                    throw new Error('请选择已启用的 Chat Completions Profile')
                                  }
                                }
                              }
                            ]
                          : [])
                      ]}
                    >
                      <Select
                        disabled={!isEditing || bindingMutation.isPending}
                        loading={modelProfilesStateQuery.isLoading}
                        options={profiles.map((profile) => {
                          const compatible = supportsStageProfile(stagePresentation.stage, profile)
                          return {
                            disabled: !profile.enabled || !compatible,
                            label: `${profile.name} · ${profile.model || '未设置模型'}${compatible ? '' : '（协议不兼容）'}`,
                            value: profile.id
                          }
                        })}
                        placeholder={
                          isMigration
                            ? '请选择已启用的 Chat Completions Profile'
                            : '请选择已启用的 Profile'
                        }
                      />
                    </Form.Item>
                    <Form.Item
                      className={styles.bindingFormItem}
                      label="Agent Runtime"
                      name="agentRuntimeId"
                      rules={[
                        { required: true, message: '请选择 Agent 运行时' },
                        ...(isMigration
                          ? [
                              {
                                validator: async (_rule: unknown, id?: string) => {
                                  if (
                                    id &&
                                    !runtimes.some(
                                      (runtime) => runtime.id === id && runtime.enabled
                                    )
                                  ) {
                                    throw new Error('请选择已启用的 Agent 运行时')
                                  }
                                }
                              }
                            ]
                          : [])
                      ]}
                    >
                      <Select
                        disabled={!isEditing || bindingMutation.isPending}
                        loading={agentRuntimesQuery.isLoading}
                        options={runtimes.map((runtime) => ({
                          disabled: !runtime.enabled,
                          label: `${runtime.name} · ${runtime.agentType}`,
                          value: runtime.id
                        }))}
                        placeholder="请选择已启用的 Agent 运行时"
                      />
                    </Form.Item>
                  </Form>
                  {isMigration && isEditing ? (
                    <p className={styles.sectionDescription}>{migrationProfileProtocolHint}</p>
                  ) : null}
                  {isMigration && hasBinding && !isEditing && projectId ? (
                    <Button
                      href={`/projects/${encodeURIComponent(projectId)}/workflow/manual`}
                      type="link"
                    >
                      返回迁移修复
                    </Button>
                  ) : null}
                </div>
              </section>
            )
          })}
        </div>
      )}
    </Fragment>
  )
}
