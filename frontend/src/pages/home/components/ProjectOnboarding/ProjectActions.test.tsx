import { MemoryRouter } from 'react-router'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ConfigProvider } from 'antd'
import { describe, expect, it, vi } from 'vitest'

import { createPatchModels } from '@/pages/project-detail/MigrationRun/patch'

import { evidence, example, listings, reviewFile, scanFinding } from './fixture'
import { demoPauseMs, isTourHidden } from './model'
import ProjectActions from './ProjectActions'

vi.mock('@/pages/project-detail/Workflow', () => ({
  default: ({
    focusedStageId,
    onStagePositioned,
    onStageClick
  }: {
    focusedStageId: string
    onStagePositioned: (node: HTMLElement | null) => void
    onStageClick: (id: string) => void
  }) => (
    <div data-testid="workflow-preview">
      <button
        key={focusedStageId}
        ref={onStagePositioned}
        data-id={focusedStageId}
        onClick={() => onStageClick(focusedStageId)}
      >
        {focusedStageId}
      </button>
    </div>
  )
}))

function showActions(userId: string, onCreate = vi.fn(), replay = false) {
  return render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <MemoryRouter
        initialEntries={[{ pathname: '/home', search: replay ? '?guide=welcome' : '' }]}
      >
        <ProjectActions
          key={userId}
          userId={userId}
          onCreate={onCreate}
          renderProjects={(actions) => actions}
        />
      </MemoryRouter>
    </ConfigProvider>
  )
}

async function beginTour(actor: ReturnType<typeof userEvent.setup>) {
  await actor.click(await screen.findByRole('button', { name: '开始导览' }))
  await screen.findByRole('group', { name: '新建项目导览' })
}

async function advanceFromSpotlight(actor: ReturnType<typeof userEvent.setup>) {
  await actor.click(screen.getByRole('button', { name: '进入源码管理' }))
  await screen.findByRole('group', { name: '源码管理导览' })
}

async function clickButton(actor: ReturnType<typeof userEvent.setup>, name: string) {
  await actor.click(await screen.findByRole('button', { name }))
}

describe('项目首页导览', () => {
  it('迁移差异与扫描依据和完成提示的源码逐行一致', () => {
    const { original, modified } = createPatchModels(reviewFile.diff!)
    expect(reviewFile.path).toBe(scanFinding.filePath)
    expect(original.value).toBe(evidence.snippet)
    expect(original.value).toBe(listings.x86.lines.join('\n'))
    expect(modified.value).toBe(listings.riscv.lines.join('\n'))
    expect(original.value.split('\n')[original.lineNumbers.indexOf(example.line)]).toContain(
      'cmovl eax, esi'
    )
    expect(modified.value.split('\n')[modified.lineNumbers.indexOf(example.line)]).toContain(
      'max a0, a0, a1'
    )
  })

  it('仅沿用明确选择过的不再显示偏好，忽略旧的计时和浏览记录', () => {
    for (const value of [
      'dismissed',
      'completed',
      '{',
      JSON.stringify({ nextShowAt: Date.now() + 86400000 })
    ]) {
      localStorage.setItem('rvport.project-onboarding.v1.legacy', value)
      expect(isTourHidden('legacy')).toBe(false)
    }
    localStorage.setItem('rvport.project-onboarding.v1.legacy', JSON.stringify({ muted: true }))
    expect(isTourHidden('legacy')).toBe(true)
    localStorage.setItem('rvport.project-onboarding.opt-out.muted', 'true')
    expect(isTourHidden('muted')).toBe(true)
  })

  it('默认每次进入都显示，勾选后仅对该账号隐藏', async () => {
    const actor = userEvent.setup()
    const first = showActions('first-visit')
    const welcome = await screen.findByRole('dialog', { name: 'x86 → RISC-V' })
    const direction = within(welcome).getByRole('heading', { level: 2, name: /x86.*RISC-V/ })
    expect(direction.nextElementSibling?.tagName).toBe('P')
    expect(direction.nextElementSibling).toHaveTextContent('哪次测量的温度更高？')
    expect(within(welcome).getByRole('list', { name: '迁移流程' }).children).toHaveLength(5)
    expect(within(welcome).getByRole('checkbox', { name: '不再显示此导览' })).not.toBeChecked()
    await clickButton(actor, '进入项目列表')
    first.unmount()

    const revisit = showActions('first-visit')
    await actor.click(await screen.findByRole('checkbox', { name: '不再显示此导览' }))
    await waitFor(() => expect(screen.getByRole('dialog')).toBeVisible())
    revisit.unmount()
    const hidden = showActions('first-visit', vi.fn(), true)
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    hidden.unmount()
    showActions('another-user')
    expect(await screen.findByRole('checkbox', { name: '不再显示此导览' })).not.toBeChecked()
  })

  it('浏览器禁用存储时仍可在当前会话记住勾选', async () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('blocked')
    })
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('blocked')
    })
    const actor = userEvent.setup()
    const first = showActions('storage-blocked')
    await actor.click(await screen.findByRole('checkbox', { name: '不再显示此导览' }))
    first.unmount()
    showActions('storage-blocked')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('欢迎页勾选后可在完成页取消，回到首页仍展示导览', async () => {
    const actor = userEvent.setup()
    const onCreate = vi.fn()
    const first = showActions('empty-account', onCreate)
    await actor.click(await screen.findByRole('checkbox', { name: '不再显示此导览' }))
    await beginTour(actor)
    await advanceFromSpotlight(actor)
    const canvas = await screen.findByTestId('workflow-preview')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(screen.queryByRole('navigation', { name: '导览路线' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '新手引导' })).not.toBeInTheDocument()
    expect(screen.getByText('点击「源码管理」节点')).toBeVisible()
    expect(screen.queryByRole('button', { name: '上传源码' })).toBeNull()
    await actor.click(within(canvas).getByRole('button', { name: 'assets' }))
    expect(screen.getByText('本例上传 ZIP，也可从 Git 导入。')).toBeVisible()
    expect(screen.getByRole('button', { name: '上传源码' })).toBeVisible()
    for (const name of ['进入知识库扫描', '进入结果评估', '进入AI 迁移流程'])
      await clickButton(actor, name)
    const repair = await screen.findByRole('group', { name: 'AI 迁移流程导览' })
    expect(screen.getByTestId('workflow-preview')).toBe(canvas)
    expect(canvas).toHaveTextContent('manual')
    expect(within(repair).getByRole('button', { name: '完成引导' })).toBeVisible()
    await clickButton(actor, '完成引导')

    const completion = await screen.findByRole('dialog', { name: '最高温仍是 23°C' })
    expect(onCreate).not.toHaveBeenCalled()
    expect(isTourHidden('empty-account')).toBe(true)
    const controls = within(completion)
    expect(controls.getByRole('complementary', { name: '零下温度示例' })).toHaveTextContent(
      '比较 −2°C 和 −9°C，两种实现都会选出 −2°C。'
    )
    const preference = controls.getByRole('checkbox', { name: '不再显示此导览' })
    expect(preference).toBeChecked()
    await actor.click(preference)
    expect(controls.getByRole('button', { name: '迁移后 · RISC-V' })).toHaveAttribute(
      'aria-pressed',
      'true'
    )
    expect(controls.getByRole('mark')).toHaveTextContent(/^max$/)
    await actor.click(controls.getByRole('button', { name: '迁移前 · x86' }))
    expect(controls.getByRole('mark')).toHaveTextContent('cmovl')
    expect(onCreate).not.toHaveBeenCalled()
    await clickButton(actor, '返回项目列表')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    await clickButton(actor, '+ 新建')
    expect(onCreate).toHaveBeenCalledOnce()
    first.unmount()
    showActions('empty-account')
    expect(await screen.findByRole('checkbox')).not.toBeChecked()
  })

  it.each(['创建并进入工作台', '创建并导入源码'])(
    '点击新建可进入示例表单，%s 仅推进导览',
    async (action) => {
      const actor = userEvent.setup()
      const onCreate = vi.fn()
      showActions('example-' + action, onCreate)
      await beginTour(actor)
      await clickButton(actor, '+ 新建')
      const dialog = await screen.findByRole('dialog', { name: /新建项目/ })
      await actor.click(within(dialog).getByRole('button', { name: action }))
      expect(await screen.findByText('点击「源码管理」节点')).toBeVisible()
      expect(onCreate).not.toHaveBeenCalled()
    }
  )

  it('首页高亮把 Tab 留在引导内，按 Esc 退出后回到新建入口', async () => {
    const actor = userEvent.setup()
    showActions('keyboard-navigation')
    await beginTour(actor)
    await waitFor(() => expect(screen.getByRole('button', { name: '退出引导' })).toHaveFocus())
    await actor.keyboard('{Shift>}{Tab}{/Shift}')
    expect(screen.getByRole('button', { name: '进入源码管理' })).toHaveFocus()
    await actor.keyboard('{Escape}')
    await waitFor(() => expect(screen.getByRole('button', { name: '+ 新建' })).toHaveFocus())
    expect(screen.queryByRole('group', { name: '新建项目导览' })).not.toBeInTheDocument()
  })

  it('手动点击可逐帧完成全部阶段，等待不会推进', async () => {
    const onCreate = vi.fn()
    showActions('manual-tour', onCreate)
    const start = await screen.findByRole('button', { name: '开始导览' })
    const tick = async (duration = demoPauseMs) => {
      await act(async () => {
        await vi.advanceTimersByTimeAsync(duration)
      })
    }
    const click = (name: string) => fireEvent.click(screen.getByRole('button', { name }))
    const target = () => document.querySelector('[data-tour-action]')
    try {
      fireEvent.click(start)
      expect(screen.queryByRole('button', { name: '暂停播放' })).not.toBeInTheDocument()
      click('下一帧')
      await screen.findByText('填写项目基本信息')
      const form = within(screen.getByRole('dialog', { name: /新建项目/ }))
      expect(form.getByRole('textbox', { name: '项目名称' })).toHaveValue('气象站最高温度')
      expect(form.getByLabelText('项目描述')).toBeInTheDocument()
      expect(form.getByRole('combobox', { name: '源架构' })).toBeInTheDocument()
      expect(form.getByRole('combobox', { name: '目标架构' })).toBeInTheDocument()
      expect(form.getByRole('button', { name: '创建并进入工作台' })).toBeVisible()
      expect(form.getByRole('button', { name: '创建并导入源码' })).toBeVisible()
      click('下一帧')
      await screen.findByText('确认迁移方向后，从这里继续导入源码。')
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'performance'] })
      click('进入源码管理')
      expect(screen.getByText('点击「源码管理」节点')).toBeVisible()
      expect(target()).toBeNull()
      expect(screen.getByRole('button', { name: '上一帧' })).toBeDisabled()
      await tick(demoPauseMs * 3)
      expect(target()).toBeNull()
      click('下一帧')
      expect(target()).toHaveTextContent('上传源码')
      await tick(demoPauseMs * 2)
      expect(target()).toHaveTextContent('上传源码')
      click('上一帧')
      expect(target()).toBeNull()
      click('下一帧')
      expect(screen.getByRole('radio', { name: '上传 ZIP' })).toBeChecked()
      expect(screen.getByText('weather-station.zip')).toBeVisible()
      click('下一帧')
      expect(target()).toHaveTextContent('当前分析基线')
      expect(screen.getByRole('region', { name: '基线源码' })).toHaveTextContent('cmovl eax, esi')
      expect(screen.getByRole('region', { name: '版本历史' })).toHaveTextContent('b7a2e94')
      click('进入知识库扫描')
      expect(screen.getByText('点击「知识库扫描」节点')).toBeVisible()
      expect(target()).toBeNull()
      click('下一帧')
      expect(target()).toHaveTextContent('新建扫描')
      expect(screen.getByText('开始扫描')).toBeVisible()
      await tick(demoPauseMs - 1)
      expect(target()).toHaveTextContent('新建扫描')
      const scanAnchor = document.querySelector('.ant-tour-target-placeholder')
      expect(scanAnchor).toBeInTheDocument()
      click('下一帧')
      expect(target()).toHaveTextContent('开始扫描')
      expect(screen.getByRole('textbox', { name: '扫描范围' })).toHaveValue('src/weather')
      expect(scanAnchor).not.toBeInTheDocument()
      expect(document.querySelector('.ant-tour-target-placeholder')).toBeInTheDocument()
      expect(screen.getByText('扫描结果')).toBeVisible()
      click('下一帧')
      const result = screen.getByRole('region', { name: '扫描结果' })
      expect(within(result).getByRole('row', { name: /max_temp\.S/ })).toBe(target())
      expect(screen.queryByText(/自动演示 ·/)).not.toBeInTheDocument()
      expect(screen.getByText('本阶段演示完毕')).toBeVisible()
      expect(screen.getByText('点「进入结果评估」继续')).toBeVisible()
      expect(target()).toHaveTextContent('src/weather/max_temp.S')
      expect(within(result).getByRole('cell', { name: '42' })).toBeVisible()
      expect(screen.getByRole('button', { name: '下一帧' })).toBeDisabled()
      click('上一帧')
      expect(target()).toHaveTextContent('开始扫描')
      click('下一帧')
      await tick(demoPauseMs * 4)
      expect(within(result).getByRole('row', { name: /max_temp\.S/ })).toBe(target())
      click('进入结果评估')
      expect(screen.getByText('点击「结果评估」节点')).toBeVisible()
      expect(target()).toBeNull()
      expect(screen.queryByRole('button', { name: '暂停播放' })).not.toBeInTheDocument()
      click('下一帧')
      expect(target()).toHaveTextContent('生成评估报告')
      click('下一帧')
      expect(target()).toHaveTextContent('cmovl')
      expect(screen.getByRole('button', { name: '设为待修复' })).toBeVisible()
      click('下一帧')
      expect(target()).toHaveTextContent('待修复')
      expect(screen.getByLabelText('源码证据')).toHaveTextContent('cmovl')
      click('进入AI 迁移流程')
      expect(screen.getByText('点击「AI 迁移流程」节点')).toBeVisible()
      expect(target()).toBeNull()
      click('下一帧')
      expect(target()).toHaveTextContent('发起迁移')
      click('下一帧')
      expect(target()).toHaveTextContent('src/weather/max_temp.S')
      expect(
        within(target() as HTMLElement).getByRole('region', { name: '单列代码差异' })
      ).toBeVisible()
      expect(screen.getByText('看完改动后，点「完成引导」')).toBeVisible()
      expect(screen.queryByText('前往模型配置')).toBeNull()
      click('完成引导')
      expect(screen.queryByRole('button', { name: '新建项目' })).not.toBeInTheDocument()
      const completion = screen.getByRole('dialog', { name: '最高温仍是 23°C' })
      expect(within(completion).getByRole('checkbox')).not.toBeChecked()
      click('返回项目列表')
      expect(onCreate).not.toHaveBeenCalled()
    } finally {
      vi.useRealTimers()
    }
  })

  it('手动返回阶段后从入口继续，退出后保持关闭', async () => {
    showActions('interrupt-demo')
    const start = await screen.findByRole('button', { name: '开始导览' })
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'performance'] })
    try {
      fireEvent.click(start)
      const click = (name: string) => fireEvent.click(screen.getByRole('button', { name }))
      click('进入源码管理')
      click('进入知识库扫描')
      await act(async () => {
        await vi.advanceTimersByTimeAsync(demoPauseMs / 2)
      })
      click('上一步')
      expect(screen.queryByRole('button', { name: '暂停播放' })).not.toBeInTheDocument()
      await act(async () => {
        await vi.advanceTimersByTimeAsync(demoPauseMs / 2)
      })
      expect(screen.getByText('点击「源码管理」节点')).toBeVisible()
      click('下一帧')
      await act(async () => {
        await vi.advanceTimersByTimeAsync(demoPauseMs - 1)
      })
      expect(screen.getByRole('button', { name: '上传源码' })).toHaveAttribute('data-tour-action')
      await act(async () => {
        await vi.advanceTimersByTimeAsync(1)
      })
      expect(document.querySelector('[data-tour-action]')).toHaveTextContent('上传源码')
      click('下一帧')
      expect(document.querySelector('[data-tour-action]')).toHaveTextContent('当前分析基线')
      click('进入知识库扫描')
      click('kb')
      expect(screen.getByRole('button', { name: '新建扫描' })).toHaveAttribute('data-tour-action')
      click('退出引导')
      await act(async () => {
        await vi.advanceTimersByTimeAsync(demoPauseMs * 3)
      })
      expect(screen.queryByRole('group', { name: '知识库扫描导览' })).not.toBeInTheDocument()
      expect(screen.getByRole('button', { name: '+ 新建' })).toBeVisible()
    } finally {
      vi.useRealTimers()
    }
  })
})
