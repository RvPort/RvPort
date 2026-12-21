import { describe, expect, it } from 'vitest'

import {
  getProjectTaskMessage,
  getProjectTaskProgress,
  getProjectTaskTypeText,
  projectArchitectureConfig,
  projectStageConfig,
  projectTaskStatusText
} from './project-status'

describe('projectArchitectureConfig', () => {
  it('keeps backend values and display labels together', () => {
    expect(projectArchitectureConfig).toEqual({
      x86_64: { value: 'x86_64', label: 'x86_64' },
      riscv64: { value: 'riscv64', label: 'RISC-V' }
    })
  })
})

describe('projectStageConfig', () => {
  it.each([
    ['PROJECT_CREATED', '项目创建', 'primary'],
    ['SOURCE_IMPORTED', '源码已导入', 'primary'],
    ['ENV_CONFIGURED', '环境已配置', 'primary'],
    ['SCANNING', '扫描中', 'warning'],
    ['REPORT_GENERATED', '报告已生成', 'primary'],
    ['WAITING_FIX', '等待修复', 'warning'],
    ['BUILD_PASSED', '构建通过', 'primary'],
    ['BUILD_FAILED', '构建失败', 'warning'],
    ['TEST_PASSED', '测试通过', 'primary'],
    ['TEST_FAILED', '测试失败', 'warning'],
    ['ARCHIVED', '已归档', 'primary']
  ] as const)('maps %s to its display configuration', (stage, label, tone) => {
    expect(projectStageConfig[stage]).toEqual({ label, tone })
  })
})

describe('project task display mappings', () => {
  it('clamps progress and only translates recognized task errors', () => {
    expect(getProjectTaskProgress(-1)).toBe(0)
    expect(getProjectTaskProgress(0)).toBe(0)
    expect(getProjectTaskProgress(125)).toBe(100)
    expect(getProjectTaskMessage('REPORT_GENERATION_FAILED')).toBe('评估报告生成失败，请查看日志。')
    expect(getProjectTaskMessage('unknown')).toBe('unknown')
    expect(getProjectTaskMessage(null)).toBeNull()
  })

  it('maps known task states and types', () => {
    expect(projectTaskStatusText.RUNNING).toBe('执行中')
    expect(getProjectTaskTypeText('AI_MIGRATION_VERIFY')).toBe('AI 构建验证')
    expect(getProjectTaskTypeText('AI_MIGRATION_OPTIMIZE')).toBe('AI 性能优化')
    expect(getProjectTaskTypeText('SOURCE_GIT_SYNC')).toBe('Git 同步')
  })
})
