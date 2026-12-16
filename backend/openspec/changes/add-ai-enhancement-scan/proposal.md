## Why

AI_ENHANCED 报告生成只做逐项复核（CONFIRMED_ISSUE / SUSPECTED_FALSE_POSITIVE / INSUFFICIENT_EVIDENCE），不主动审查扫描结果合理性、不剔除或优化不合理条目；低质量扫描结论全部进入人工复核工作台与迁移投影。应在同一次 AI 复核会话中叠加增强审查（KEEP/REMOVE/ADJUST），由人工复核工作台最终把关，迁移继承人工确认结果。

## What Changes

- AI 复核会话双输出：`output/results.jsonl`（既有复核合同不变）+ 伴生 `output/enhance_result.json`（ai-enhance.v1：verdict KEEP/REMOVE/ADJUST、confidence 0-1、双语理由、sourceRefs 证据引用、字段级 adjustment）。
- 增强输出原子校验：条目覆盖（enhancements ∪ skipped 对齐期望 id）、verdict 枚举、REMOVE/ADJUST 必须引用 allowed 集（reader 引用形态）、KEEP 禁带 adjustment、ADJUST 至少一个修正字段且 suggestion 双语成对；任一违规整份拒绝（REPORT_ENHANCEMENT_OUTPUT_INVALID）。
- 新表 `report_enhancement_suggestions`（changeset 0146）：(report_id,item_id) 唯一、verdict/state CHECK、决策完整性 CHECK（PROPOSED 双空 / ACCEPTED+OVERTURNED 带决策人与时间）。发布时覆盖式重置 PROPOSED，已处置历史行保留审计。
- 工作台处置动作：`ACCEPT_ENHANCEMENT`（REMOVE→条目 EXCLUDED 且 exclusion_reason 记 AI 理由、ADJUST→仅展示层合并 ai_enhancement 列、original_snapshot 不动）与 `OVERTURN_ENHANCEMENT`（仅记录）；AI 建议永不自动生效，decided_by 记人工操作人。
- 报告文档新增 `enhancementSummary` 节（verdict 计数 + 被建议剔除条目清单及理由）；生成面板显示「AI 增强：剔除 N · 优化 M」。findings 权威表全程只读。
- 条目列表/详情响应携带 enhancement 字段；缺 enhance_result.json 时兼容为空（技能旧版/STANDARD 不受影响）。

## Capabilities

### New Capabilities

- `report-enhancement-suggestions`：AI 增强建议的产生、校验、落库、人工处置与报告呈现合同。

### Modified Capabilities

- `report-ai-review`：复核会话叠加增强审查合同（双输出文件、原子校验、enhancementFile 提示）。

## Impact

- 实现仅限 backend + frontend：ReportAiReviewRuntime/Workspace（prompt 与解析）、ReportEnhancementValidator/Suggestion/Repository（新）、ReportReviewPublication、ReviewAction/ReviewWorkspaceService/Repository、ReportReviewRenderer、Liquibase 0146；前端 EnhancementCard/ReviewItemEvidence/AssessmentReviewBrowser/ReviewListFilters/类型。
- 跨端技能契约（riscv-enhance-scan / 平台运行模式叠加章节）由 rvport-skills 仓库独立 PR 维护，平台侧以探针提示词兼容运行。
- 迁移链路零改动：增强剔除的条目经人工确认 EXCLUDED 后天然不进投影（人工复核为唯一过滤器的既有语义）。
