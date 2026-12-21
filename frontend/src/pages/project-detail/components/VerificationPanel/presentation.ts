import { isAxiosError } from 'axios'

import type { AiMigrationVerification } from '@/types/project/ai-migration'

const messages: Record<string, string> = {
  AI_MIGRATION_MODEL_NOT_CONFIGURED: '请先在账号的模型配置中绑定 AI 迁移模型。',
  AI_MIGRATION_OPTIMIZE_RUN_NOT_SUCCEEDED: '迁移尚未成功，暂不能发起性能优化。',
  AI_MIGRATION_OPTIMIZE_VERIFY_NOT_SUCCEEDED: '请先完成构建验证，再发起性能优化。',
  AI_MIGRATION_OPTIMIZE_ALREADY_RUNNING: '该迁移已有进行中的优化，正在读取已有记录。',
  AI_MIGRATION_VERIFY_RUN_NOT_SUCCEEDED: '迁移尚未成功，暂不能发起 AI 构建验证。',
  AI_MIGRATION_VERIFY_WORKSPACE_UNAVAILABLE: '该迁移运行的工作区不可用，无法发起验证。',
  AI_MIGRATION_VERIFY_NOTHING_TO_VERIFY: '该迁移没有实际代码改动，无需验证。',
  AI_MIGRATION_VERIFY_ALREADY_RUNNING: '该迁移已有进行中的验证，正在读取已有记录。',
  SOURCE_WORKSPACE_CHANGED: '项目源码已前进，修复无法快进发布；请在源码管理手动处理。',
  AI_MIGRATION_VERIFY_NO_FIX_TO_PUBLISH: '该验证没有可发布的修复。',
  AI_MIGRATION_VERIFY_FIX_UNAVAILABLE: '验证修复工作区不可读，请回查运行记录后重试。'
}

export function stageLaunchError(error: unknown, fallback: string) {
  if (!isAxiosError(error)) return fallback
  const payload = error.response?.data
  const body = payload?.error ?? payload
  if (error.response?.status === 401 || error.response?.status === 403)
    return '没有权限执行此操作，请核对登录状态和项目权限。'
  return messages[body?.code] ?? body?.message ?? fallback
}

export function verificationLabel(run: AiMigrationVerification) {
  if (run.status === 'SUCCEEDED') {
    const labels = { PASS: '验证通过', PARTIAL: '部分通过', FAIL: '验证失败' }
    return run.summary?.verifyStatus
      ? labels[run.summary.verifyStatus]
      : '验证任务已完成，结论暂不可用'
  }
  return (
    {
      PENDING: '等待验证',
      RUNNING: '验证进行中',
      FAILED: '验证失败',
      CANCELLED: '验证已取消',
      TIMEOUT: '验证已超时'
    }[run.status] ?? '验证状态未知'
  )
}

export function isActiveVerification(run?: AiMigrationVerification) {
  return run?.status === 'PENDING' || run?.status === 'RUNNING'
}
