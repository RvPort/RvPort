import type { XYPosition } from '@xyflow/react'

import type { WorkflowStageId } from './topology'

export const WORKFLOW_STAGE_WIDTH = 216
export const WORKFLOW_STAGE_HEIGHT = 94

export const canvasStagePositions = {
  project: { x: 86, y: 172 },
  assets: { x: 330, y: 172 },
  kb: { x: 616, y: 172 },
  report: { x: 1076, y: 172 },
  manual: { x: 1736, y: 172 },
  env: { x: 86, y: 479 },
  'x86-build': { x: 330, y: 479 },
  'rv-dependency-analysis': { x: 616, y: 479 },
  'memory-order-analysis': { x: 846, y: 479 },
  'floating-point-analysis': { x: 1076, y: 479 },
  build: { x: 1384, y: 479 },
  test: { x: 1616, y: 479 },
  'test-comparison': { x: 1848, y: 479 },
  'performance-optimization': { x: 2080, y: 479 },
  archive: { x: 2394, y: 310 }
} satisfies Record<Exclude<WorkflowStageId, 'optimize'>, XYPosition>

export const recommendedGroup = {
  id: 'recommended',
  title: '推荐主线',
  x: 60,
  y: 124,
  width: 1922,
  height: 173
} as const

const verificationGroup = {
  id: 'optimization-test',
  title: '修复后验证与优化',
  x: 1360,
  y: 394,
  width: 960,
  height: 230
} as const

export const canvasGroups = [
  recommendedGroup,
  { id: 'source-data', title: '基础准备', x: 60, y: 394, width: 510, height: 230 },
  { id: 'source-scan', title: '扫描与评估', x: 592, y: 130, width: 732, height: 494 },
  verificationGroup
] as const

export const verificationInputOffset =
  canvasStagePositions.manual.x +
  WORKFLOW_STAGE_WIDTH / 2 -
  (verificationGroup.x + verificationGroup.width / 2)

export const assessmentJunction = { id: 'assessment-input', x: 1308, y: 601 } as const
export const assessmentInputPort = {
  x: canvasStagePositions.report.x + WORKFLOW_STAGE_WIDTH / 2,
  y: canvasStagePositions.report.y + WORKFLOW_STAGE_HEIGHT
}

export const canvasJunctions = [
  assessmentJunction,
  { id: 'archive-input', x: 2355, y: 357 }
] as const

export type WorkflowGroupTone = (typeof canvasGroups)[number]['id']
export type WorkflowEdgeRelation = 'required' | 'recommended' | 'evidence' | 'feedback'

export interface WorkflowEdgeDefinition {
  id: string
  source: string
  target: string
  relation: WorkflowEdgeRelation
  route?:
    | 'analysis-source'
    | 'analysis-fork'
    | 'analysis-enhancement'
    | 'scan-enhancement'
    | 'analysis-result'
    | 'assessment-input'
    | 'archive-input'
    | 'verification-result'
  label?: string
  arrow?: false
  sourceHandle?: string
  targetHandle?: string
}

export const supplementalAnalysisIds = [
  'rv-dependency-analysis',
  'memory-order-analysis',
  'floating-point-analysis'
] as const

export const workflowEdges: WorkflowEdgeDefinition[] = [
  { id: 'project-assets', source: 'project', target: 'assets', relation: 'recommended' },
  { id: 'assets-kb', source: 'assets', target: 'kb', relation: 'recommended' },
  { id: 'kb-report', source: 'kb', target: 'report', relation: 'recommended' },
  { id: 'report-manual', source: 'report', target: 'manual', relation: 'recommended' },
  { id: 'env-x86-build', source: 'env', target: 'x86-build', relation: 'required' },
  ...(['memory-order-analysis', 'floating-point-analysis'] as const).map(
    (target): WorkflowEdgeDefinition => ({
      id: `assets-${target}`,
      source: 'assets',
      sourceHandle: 'bottom',
      target,
      targetHandle: 'source-input',
      relation: 'required',
      route: 'analysis-source'
    })
  ),
  ...supplementalAnalysisIds.map((target): WorkflowEdgeDefinition => {
    const required = target === 'rv-dependency-analysis'
    return {
      id: `x86-build-${target}`,
      source: 'x86-build',
      target,
      sourceHandle: required ? undefined : 'enhancement',
      targetHandle: 'top',
      relation: required ? 'required' : 'evidence',
      route: required ? 'analysis-fork' : 'analysis-enhancement',
      label: target === 'floating-point-analysis' ? '可选增强' : undefined
    }
  }),
  {
    id: 'x86-build-kb',
    source: 'x86-build',
    target: 'kb',
    sourceHandle: 'top',
    targetHandle: 'bottom',
    relation: 'evidence',
    route: 'scan-enhancement',
    label: '编译数据库'
  },
  ...supplementalAnalysisIds.map((source): WorkflowEdgeDefinition => ({
    id: `${source}-assessment-input`,
    source,
    target: 'assessment-input',
    sourceHandle: 'bottom',
    relation: 'evidence',
    route: 'analysis-result',
    arrow: false
  })),
  {
    id: 'assessment-input-report',
    source: 'assessment-input',
    target: 'report',
    targetHandle: 'bottom',
    relation: 'evidence',
    route: 'assessment-input',
    label: '有结果时汇入评估'
  },
  {
    id: 'manual-verification',
    source: 'manual',
    target: 'group-optimization-test',
    sourceHandle: 'bottom',
    targetHandle: 'top',
    relation: 'evidence',
    route: 'verification-result',
    label: '基于修复结果'
  },
  {
    id: 'manual-assets',
    source: 'manual',
    target: 'assets',
    sourceHandle: 'top',
    targetHandle: 'top',
    relation: 'feedback',
    label: '源码已更新，请重新确认分析基线'
  },
  ...(['recommended', 'optimization-test'] as const).map((group): WorkflowEdgeDefinition => ({
    id: `${group}-archive-input`,
    source: `group-${group}`,
    target: 'archive-input',
    sourceHandle: 'artifacts',
    relation: 'evidence',
    route: 'archive-input',
    arrow: false
  })),
  {
    id: 'archive-input-archive',
    source: 'archive-input',
    target: 'archive',
    relation: 'evidence',
    label: '汇总已有产物'
  }
]
