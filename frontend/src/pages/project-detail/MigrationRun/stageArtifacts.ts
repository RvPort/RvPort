import type {
  AiMigrationOptimizeHotspot,
  OptimizationRegression
} from '@/types/project/ai-migration'

type Fields = Record<string, unknown>
function fields(value: unknown): Fields {
  return value && typeof value === 'object' && !Array.isArray(value) ? (value as Fields) : {}
}
function text(value: unknown) {
  return typeof value === 'string' ? value.trim() : ''
}
function number(value: unknown) {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : undefined
}
function count(value: unknown) {
  return Number.isSafeInteger(value) ? number(value) : undefined
}
function percentage(value: unknown) {
  const n = number(value)
  return n !== undefined && n <= 100 ? n : undefined
}
function regression(value: unknown): OptimizationRegression | undefined {
  const r = fields(value)
  const verdict = (x: unknown) => (x === 'PASS' || x === 'FAIL' || x === 'NOT_RUN' ? x : undefined)
  if (!verdict(r.correctness) && !verdict(r.l2_regress)) return
  return {
    correctness: verdict(r.correctness),
    l2_regress: verdict(r.l2_regress),
    note: text(r.note)
  }
}
function hotspot(value: unknown): AiMigrationOptimizeHotspot {
  const row = fields(value)
  const metrics = fields(row.metrics)
  const name = text(row.hotspot)
  if (!name) throw new Error('缺少热点标识')
  const comparisons = [
    ['每元素指令数', 'instret_per_elem'],
    ['块倒数吞吐量（周期）', 'block_rthroughput'],
    ['每周期指令数（IPC）', 'ipc']
  ].flatMap(([label, key]) => {
    const before = number(metrics[key + '_baseline'])
    const after = number(metrics[key + '_variant'])
    return before !== undefined && after !== undefined ? [{ label, before, after }] : []
  })
  const winner = Array.isArray(row.ab_variants)
    ? row.ab_variants.map(fields).find((item) => item.winner === true)
    : undefined
  return {
    hotspot: name,
    files: Array.isArray(row.files) ? [...new Set(row.files.map(text).filter(Boolean))] : [],
    tier: row.tier === 'hot' || row.tier === 'warm' || row.tier === 'cold' ? row.tier : undefined,
    conclusion: text(row.conclusion),
    regression: regression(row.regression),
    strategy: text(winner?.kind),
    environment: text(row.env),
    comparisons
  }
}

export function parseOptimization(value: unknown) {
  const raw = fields(value)
  const status = text(raw.status) || text(raw.result)
  const failed = /^FAIL(?:\s*:|$)/.test(status)
  if (!failed && (status !== 'DONE' || !Array.isArray(raw.hotspots)))
    throw new Error('优化结果格式无效')
  const evidence = fields(raw.toolchain_evidence)
  const hotspots = Array.isArray(raw.hotspots)
    ? raw.hotspots.filter((item) => !failed || text(fields(item).hotspot)).map(hotspot)
    : []
  const result = regression(raw.regression)
  const hasFailure = (r?: OptimizationRegression) =>
    r?.correctness === 'FAIL' || r?.l2_regress === 'FAIL'
  return {
    failed,
    regressionFailed: hasFailure(result) || hotspots.some((h) => hasFailure(h.regression)),
    reason:
      text(raw.reason) || text(raw.failure_code) || status.split(':').slice(1).join(':').trim(),
    conclusion: text(raw.conclusion),
    hotspots,
    regression: result,
    llvm: text(evidence.llvm_mca),
    required: text(evidence.llvm_mca_required)
  }
}

export function parseVerification(value: unknown) {
  const raw = fields(value)
  if (!Array.isArray(raw.targets)) throw new Error('验证结果格式无效')
  const targets = raw.targets.map((item: unknown) => {
    const row = fields(item)
    const stats = fields(row.caseStats)
    const coverage = fields(row.coverage)
    const repair = fields(row.reflow)
    const files = Array.isArray(repair.files)
      ? [...new Set(repair.files.map(text).filter(Boolean))]
      : []
    const rounds = count(repair.rounds)
    const repaired = repair.repaired === true
    const reason = text(repair.reason)
    const name = text(row.name)
    if (!name) throw new Error('缺少验证目标名称')
    return {
      name,
      status: text(row.status),
      entryCount:
        count(row.entryCount) ?? (Array.isArray(row.entries) ? row.entries.length : undefined),
      passed: count(stats.passed),
      failed: count(stats.failed),
      skipped: count(stats.skipped),
      line: percentage(coverage.line),
      branch: percentage(coverage.branch),
      reflow:
        repaired || rounds || files.length || reason
          ? { repaired, rounds, files, reason }
          : undefined,
      comparison: text(row.baselineComparison),
      reason: text(row.reason) || text(row.failureReason),
      benchmark: text(row.benchmark)
    }
  })
  const skipped = Array.isArray(raw.skipped)
    ? raw.skipped.map((v: unknown) => {
        const item = fields(v)
        return {
          id: text(item.id),
          reason: text(item.reason),
          unneeded: item.status === 'NO_WORK_NEEDED'
        }
      })
    : []
  return { targets, skipped }
}
export type VerificationResult = ReturnType<typeof parseVerification>
export type OptimizationResult = ReturnType<typeof parseOptimization>
