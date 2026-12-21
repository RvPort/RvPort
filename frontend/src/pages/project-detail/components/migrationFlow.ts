export type MigrationFlowStep = {
  title: string
  label: string
  status: 'wait' | 'process' | 'finish' | 'error'
}

export const migrationStepTitles = ['AI 迁移', 'AI 构建验证', '性能优化'] as const
