import { screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'

import { renderWithQueryClient as render } from '@/test/test-utils'

import { samplePatch } from '../testFixtures'
import VerifyReview from './VerifyReview'

import runStyles from '../index.module.scss'

// 与第①步同构的审查容器断言：第①步审查模式是 workspace[data-review] 两栏网格
// （左 FileReview + 右 FileTree 常驻）。VerifyReview 必须渲染同一容器结构，
// 否则审查窗口观感与第①步不一致（此前 files 侧栏是常 hidden 的绝对定位抽屉）。
describe('VerifyReview layout parity with step-1 review', () => {
  it('renders the review inside a workspace[data-review] container', async () => {
    render(<VerifyReview patch={samplePatch} reason="AI_MIGRATION_VERIFY_TARGET_FAILED" />)
    const review = await screen.findByRole('region', { name: '验证修复审查' })
    const workspace = review.closest(`.${runStyles.workspace}`)
    expect(workspace).not.toBeNull()
    expect(workspace).toHaveAttribute('data-review')
    expect(workspace).toHaveAttribute('data-flow-review')
  })

  it('keeps the file tree pane mounted beside the review instead of a hidden drawer', async () => {
    render(<VerifyReview patch={samplePatch} reason="AI_MIGRATION_VERIFY_TARGET_FAILED" />)
    const aside = await screen.findByRole('complementary', { name: '修复文件列表' })
    // 常驻右栏：不靠 hidden 属性切换（第①步三栏布局里 FileTree 始终渲染）
    expect(aside).not.toHaveAttribute('hidden')
    expect(aside.closest(`.${runStyles.workspace}`)).not.toBeNull()
  })

  it('renders the conclusion form immediately for no-fix runs without a loading loop', async () => {
    // 回归：无修复（patch 为空）时 noFix 形态直接渲染结论视图，不再卡"正在读取修复改动…"
    render(<VerifyReview patch="" noFix />)
    await screen.findByRole('region', { name: '验证修复审查' })
    expect(screen.queryByText('正在读取修复改动…')).not.toBeInTheDocument()
    // 无补丁 → 结论视图（无代码差异切换）
    expect(screen.queryByRole('button', { name: /代码差异/ })).not.toBeInTheDocument()
  })

  it('shows the report card in the right pane for no-fix runs with published reports', async () => {
    // noFix + 已发布报告：右栏渲染报告目标列表（替代空文件树），点开展开原文
    render(<VerifyReview patch="" noFix reports={[{ target: 'crc32', report: '# crc32 验证报告', coverage: null }]} />)
    const card = await screen.findByLabelText('验证报告')
    expect(card).toBeInTheDocument()
    await userEvent.setup().click(screen.getByRole('button', { name: /docs\/verification\/crc32\/report.md/ }))
    expect(await screen.findByText(/crc32 验证报告/)).toBeInTheDocument()
  })
})
