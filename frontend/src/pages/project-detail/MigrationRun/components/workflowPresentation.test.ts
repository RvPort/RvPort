import { expect, it } from 'vitest'

import type { AiMigrationVerification } from '@/types/project/ai-migration'

import {
  migrationWorkflowSteps,
  reportStatus,
  reportVerification,
  verificationPrerequisite,
  verificationVersion
} from './workflowPresentation'

const verification = (overrides: Partial<AiMigrationVerification>): AiMigrationVerification => ({
  id: 'verify-1',
  projectId: 'project-1',
  migrationRunId: 'run-1',
  taskId: null,
  status: 'SUCCEEDED',
  summary: { verifyStatus: 'PASS', verifiedHead: 'current' },
  artifacts: [],
  createdAt: '2026-12-11T08:00:00Z',
  startedAt: null,
  finishedAt: null,
  ...overrides
})

it.each([
  ['PASS', '验证通过', 'finish'],
  ['PARTIAL', '部分通过', 'error'],
  ['FAIL', '验证失败', 'error'],
  [undefined, '验证任务已完成，结论暂不可用', 'error']
] as const)(
  'does not confuse successful execution with the %s verdict',
  (verdict, label, status) => {
    const steps = migrationWorkflowSteps(
      'SUCCEEDED',
      verification({ summary: { verifyStatus: verdict, verifiedHead: 'current' } }),
      false,
      false,
      false,
      'current'
    )
    expect(steps[1]).toMatchObject({ title: 'AI 构建验证', label, status })
    expect(steps.filter((step) => step.status === 'finish')).toHaveLength(
      verdict === 'PASS' ? 2 : 1
    )
    expect(steps[2]).toMatchObject({ title: '性能优化', label: '等待验证通过', status: 'wait' })
  }
)

it.each([
  ['PENDING', '等待验证', 'process'],
  ['RUNNING', '验证进行中', 'process'],
  ['FAILED', '验证失败', 'error'],
  ['CANCELLED', '验证已取消', 'error'],
  ['TIMEOUT', '验证已超时', 'error']
] as const)('preserves the %s verification state', (taskStatus, label, status) => {
  expect(
    migrationWorkflowSteps(
      'SUCCEEDED',
      verification({ status: taskStatus }),
      false,
      false,
      false,
      'current'
    )[1]
  ).toMatchObject({ label, status })
})

it('distinguishes loading, read failure and absence without treating cached success as current', () => {
  expect(migrationWorkflowSteps('SUCCEEDED', undefined, true, false)[1].label).toBe('正在读取')
  expect(migrationWorkflowSteps('SUCCEEDED', undefined, false, false)[1].label).toBe('待验证')
  expect(migrationWorkflowSteps('SUCCEEDED', verification({}), false, true)[1]).toMatchObject({
    label: '读取失败',
    status: 'error'
  })
  expect(migrationWorkflowSteps('RUNNING', undefined, true, false)[1]).toMatchObject({
    label: '等待迁移完成',
    status: 'wait'
  })
})

it('marks queued work as active and does not mark skipped verification as passed', () => {
  expect(migrationWorkflowSteps('QUEUED', undefined, true, false)[0].status).toBe('process')
  expect(migrationWorkflowSteps('SUCCEEDED', undefined, false, false, true)[1]).toMatchObject({
    label: '无需验证',
    status: 'wait'
  })
})

it.each([
  ['old', '历史版本记录'],
  [undefined, '适用版本未知']
] as const)('does not count a PASS on %s as current', (verifiedHead, label) => {
  const prior = verification({ summary: { verifyStatus: 'PASS', verifiedHead } })
  expect(
    migrationWorkflowSteps(
      'SUCCEEDED',
      prior,
      false,
      false,
      false,
      verificationVersion(prior, 'current')
    )[1]
  ).toMatchObject({ label, status: 'wait' })
})

const report = {
  hash: 'report',
  shortHash: 'report',
  message: '',
  time: '',
  label: '验证报告更新',
  structured: true,
  current: true,
  type: 'manual',
  stage: 'end',
  src: 'rvport-agent',
  reason: 'verify-report'
}
const base = { ...report, hash: 'end', current: false, reason: 'editor-save' }
const verified = verification({
  summary: { verifiedHead: 'start', verifyEndHead: 'end', verifyStatus: 'PASS' }
})

it('uses the verification end commit and skips only contiguous system report updates', () => {
  expect(verificationVersion(verified, 'end')).toBe('current')
  expect(verificationVersion(verified, 'start')).toBe('historical')
  expect(
    verificationVersion(verified, 'report', [
      report,
      { ...report, hash: 'older-report', current: false },
      base
    ])
  ).toBe('current')
  expect(verificationVersion(verified, undefined, [report, base])).toBe('unknown')
  expect(verificationVersion(verified, 'report', [report])).toBe('historical')
  expect(verificationVersion(verified, 'report', [base, report])).toBe('historical')
})

it.each([
  { reason: 'editor-save' },
  { reason: 'optimize-apply' },
  { src: 'user' },
  { structured: false },
  { stage: 'start' },
  { type: 'ai' }
])('does not carry a verdict across %o', (change) => {
  expect(
    verificationVersion(verified, 'report', [
      report,
      { ...report, hash: 'other', current: false, ...change },
      base
    ])
  ).toBe('historical')
})

it('links a report to one verification with a matching time and immediate predecessor only', () => {
  const entry = { ...report, time: '2026-12-11 08:00:00 +0000' }
  const row = verification({
    finishedAt: '2026-12-11T08:00:02Z',
    summary: {
      ...verified.summary,
      reportPublication: { status: 'PUBLISHED', projectCommit: 'project' }
    }
  })
  expect(reportVerification(entry, [entry, base], [row])).toBe(row)
  expect(reportVerification(entry, [entry, base], [row, { ...row, id: 'other' }])).toBeUndefined()
  expect(reportVerification(entry, [entry, { ...base, hash: 'other' }], [row])).toBeUndefined()
  expect(
    reportVerification(entry, [entry, base], [{ ...row, startedAt: '2026-12-11T08:00:01Z' }])
  ).toBeUndefined()
  expect(
    reportVerification(
      entry,
      [entry, base],
      [{ ...row, summary: { ...row.summary, reportPublication: { status: 'SKIPPED' } } }]
    )
  ).toBeUndefined()
  expect(reportStatus(row.summary)).toBe('已发布')
  expect(
    reportStatus({ reportPublication: { status: 'SKIPPED', reason: 'SOURCE_WORKSPACE_CHANGED' } })
  ).toContain('项目源码已更新')
  expect(reportStatus({ reportPublication: { status: 'FAILED' } })).toBe('发布失败')
  expect(reportStatus(null)).toBeUndefined()
})
it('warns only about concrete prerequisite risks', () => {
  expect(verificationPrerequisite(verified, verified.id, 'current')).toBeUndefined()
  const warning = verificationPrerequisite(
    verification({ summary: { verifyStatus: 'PARTIAL' } }),
    'newer',
    'historical'
  )
  expect(warning).toContain('最近一次验证未成功')
  expect(warning).toContain('验证仅部分通过')
  expect(warning).toContain('当前代码与验证版本不同')
  expect(verificationPrerequisite(verified, verified.id, 'unknown')).toContain('无法确认')
})
