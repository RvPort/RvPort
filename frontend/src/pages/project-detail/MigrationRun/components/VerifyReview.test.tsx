import { screen } from '@testing-library/react'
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
})
