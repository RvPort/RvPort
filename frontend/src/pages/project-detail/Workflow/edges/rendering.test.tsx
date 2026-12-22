import { type ReactNode } from 'react'
import { render, screen } from '@testing-library/react'
import { type EdgeProps, Position } from '@xyflow/react'
import { describe, expect, it, vi } from 'vitest'

import { FeedbackEdge } from './FeedbackEdge'
import { getAssessmentSweepPath, getFeedbackRoute } from './routing'
import { WorkflowSmoothStepEdge } from './WorkflowSmoothStepEdge'

vi.mock('@xyflow/react', async (load) => ({
  ...(await load<typeof import('@xyflow/react')>()),
  BaseEdge: ({ id, path, markerEnd }: { id: string; path: string; markerEnd?: string }) => (
    <path id={id} d={path} markerEnd={markerEnd} />
  ),
  EdgeLabelRenderer: ({ children }: { children: ReactNode }) => (
    <foreignObject>{children}</foreignObject>
  )
}))

const edge: EdgeProps = {
  id: 'manual-assets',
  source: 'manual',
  target: 'assets',
  sourceX: 1844,
  sourceY: 172,
  targetX: 438,
  targetY: 172,
  sourcePosition: Position.Top,
  targetPosition: Position.Top,
  selected: false,
  animated: false,
  deletable: false,
  selectable: false
}

describe('workflow edge rendering', () => {
  it('starts the baseline flow towards the source card without hovering', () => {
    const { container } = render(
      <svg>
        <FeedbackEdge {...edge} label="源码已更新，请重新确认分析基线" markerEnd="url(#new)" />
      </svg>
    )
    const sweep = container.querySelector('[data-baseline-flow="true"]')
    expect(screen.getByText('源码已更新，请重新确认分析基线')).toHaveAttribute('x', '1141')
    expect(sweep).toHaveAttribute('data-sweeping', 'true')
    expect(sweep?.querySelector('path')).toHaveAttribute(
      'd',
      getFeedbackRoute(1844, 172, 438, 172).path
    )
    expect(container.querySelector('path')).toHaveAttribute('marker-end', 'url(#new)')
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })

  it('shows the enhancement label on the open lane and retains the arrow at the scan card', () => {
    const { container } = render(
      <svg>
        <WorkflowSmoothStepEdge
          {...edge}
          id="x86-build-kb"
          sourceX={438}
          sourceY={479}
          targetX={724}
          targetY={266}
          label="编译数据库"
          markerEnd="url(#arrow)"
        />
      </svg>
    )
    expect(screen.getByText('编译数据库')).toHaveAttribute('x', '581')
    expect(screen.getByText('编译数据库')).toHaveAttribute('y', '319')
    expect(container.querySelector('path')).toHaveAttribute('marker-end', 'url(#arrow)')
  })

  it('starts and stops the overlay sweep while retaining it for the fade-out', () => {
    const view = render(
      <svg>
        <WorkflowSmoothStepEdge {...edge} />
      </svg>
    )
    const sweep = view.container.querySelector('g[aria-hidden="true"]')
    expect(sweep).not.toHaveAttribute('data-sweeping')
    view.rerender(
      <svg>
        <WorkflowSmoothStepEdge {...edge} data={{ sourceHovered: true }} />
      </svg>
    )
    expect(sweep).toHaveAttribute('data-sweeping', 'true')
    expect(sweep?.querySelector('path')).toHaveAttribute(
      'd',
      view.container.querySelector('path')?.getAttribute('d')
    )
    expect(sweep?.querySelector('path')).toHaveAttribute('pathLength', '100')
    view.rerender(
      <svg>
        <WorkflowSmoothStepEdge {...edge} />
      </svg>
    )
    expect(sweep).toBeInTheDocument()
    expect(sweep).not.toHaveAttribute('data-sweeping')
  })

  it('draws the analysis sweep and arrival at fixed endpoints and keeps the trace for keyboard focus', () => {
    const input = {
      ...edge,
      id: 'memory-order-analysis-assessment-input',
      source: 'memory-order-analysis',
      target: 'assessment-input',
      sourceX: 954,
      sourceY: 573,
      sourcePosition: Position.Bottom
    }
    const view = render(
      <svg>
        <WorkflowSmoothStepEdge {...input} data={{ highlightAssessment: true, sweep: true }} />
      </svg>
    )
    const sweep = view.container.querySelector('g[data-single-pass="true"]')
    const path = getAssessmentSweepPath(954, 573)
    expect(sweep).toHaveAttribute('data-sweeping', 'true')
    expect(sweep?.querySelector('path')).toHaveAttribute('d', path)
    expect(sweep?.querySelector('g')).toHaveAttribute('transform', 'translate(1184 266)')
    expect(view.container.querySelector('path[aria-hidden="true"]')).toHaveAttribute('d', path)
    expect(view.container.querySelector('path[id]')).toHaveAttribute('d', 'M 954 573 V 601')

    view.rerender(
      <svg>
        <WorkflowSmoothStepEdge {...input} data={{ highlightAssessment: true, sweep: false }} />
      </svg>
    )
    expect(sweep).not.toHaveAttribute('data-sweeping')
    expect(view.container.querySelector('path[aria-hidden="true"]')).toHaveAttribute('d', path)

    view.rerender(
      <svg>
        <WorkflowSmoothStepEdge {...input} />
      </svg>
    )
    expect(sweep).not.toBeInTheDocument()
    expect(view.container.querySelector('path[aria-hidden="true"]')).not.toBeInTheDocument()
  })
})
