## ADDED Requirements

### Requirement: 增强建议的产生与落库

AI_ENHANCED 报告发布时，系统 SHALL 将校验通过的增强建议以 PROPOSED 状态落库到 `report_enhancement_suggestions`；重新生成 SHALL 覆盖式重置该报告的全部 PROPOSED 建议并保留已处置（ACCEPTED/OVERTURNED）行作审计。

#### Scenario: 发布时建议落库

- **WHEN** AI_ENHANCED 报告发布且 AI 会话产出了合法的 enhance_result.json
- **THEN** 每条 enhancement 以 PROPOSED 落库，绑定 (report_id, item_id)
- **AND** findings 权威表不发生任何写操作

#### Scenario: 重新生成覆盖旧建议

- **WHEN** 同一报告重新生成并再次发布
- **THEN** 旧 PROPOSED 建议被替换为最新会话的建议
- **AND** 已 ACCEPTED/OVERTURNED 的历史行保留

### Requirement: 增强输出的原子校验

平台 SHALL 对 enhance_result.json 作全有全无校验：enhancements 与 skipped 合并后恰好覆盖本批条目 id（无缺失、无重复、无编造）；verdict 限 KEEP/REMOVE/ADJUST；confidence 必填且 0-1；reason/reasonEn 双语必填；REMOVE/ADJUST 的 sourceRefs 非空且逐串命中该条目 allowed 集；KEEP 的 adjustment 为 null；ADJUST 的 adjustment 至少一个修正字段且 suggestion/suggestionEn 成对。任一违规 SHALL 整份拒绝并使任务失败（REPORT_ENHANCEMENT_OUTPUT_INVALID）。

#### Scenario: REMOVE 缺证据引用被拒

- **WHEN** enhance_result.json 中某 REMOVE 条目的 sourceRefs 为空
- **THEN** 整份输出被拒绝，报告任务失败并给出 REPORT_ENHANCEMENT_OUTPUT_INVALID

#### Scenario: 缺失文件兼容

- **WHEN** AI 会话未产出 enhance_result.json
- **THEN** 增强建议为空集合，报告正常发布（技能旧版兼容）

### Requirement: 人工处置是唯一生效通道

AI 建议永不自动生效。接受 REMOVE SHALL 将条目置 EXCLUDED 且 exclusion_reason 记录 AI 理由（decided_by 记人工操作人）；接受 ADJUST SHALL 仅合并展示层（ai_enhancement 列），不动 original_snapshot；推翻 SHALL 仅记录处置而不改动条目。非 PROPOSED 建议的再次处置 SHALL 报冲突。

#### Scenario: 接受 REMOVE 剔除条目

- **WHEN** 用户在工作台对 REMOVE 建议点击接受
- **THEN** 条目 review_state 变为 EXCLUDED，exclusion_reason 为 AI 理由，建议行变 ACCEPTED 且 decided_by 为操作人

#### Scenario: 推翻不改动条目

- **WHEN** 用户对任一建议点击推翻
- **THEN** 条目的 reviewState 与展示数据不变，建议行变 OVERTURNED

### Requirement: 增强结果透明呈现

报告文档 SHALL 包含 enhancementSummary 节（verdict 计数与被建议剔除条目的 id/标题/理由清单），无建议时节稳定存在；生成面板对完成的 AI_ENHANCED 报告 SHALL 显示增强计数；工作台条目 SHALL 携带建议（verdict、confidence、双语理由、证据引用），仅 PROPOSED 渲染处置按钮。

#### Scenario: 报告含剔除清单

- **WHEN** 含 REMOVE 建议的报告发布完成
- **THEN** 报告 JSON/HTML 的 enhancementSummary.removed 列出被建议剔除条目的 id、标题与理由
