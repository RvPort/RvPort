## ADDED Requirements

### Requirement: AI 复核会话叠加增强审查结论

AI_ENHANCED 模式下，单次 AI 复核会话 SHALL 同时产出逐项复核结论（output/results.jsonl，既有行合同不变）与增强审查结论（伴生 output/enhance_result.json，ai-enhance.v1）；manifest SHALL 向会话提示 enhancementFile 位置；STANDARD 模式 SHALL 不产出增强建议。

#### Scenario: 会话双输出

- **WHEN** AI_ENHANCED 复核会话按合同完成
- **THEN** results.jsonl 与 enhance_result.json 同时存在且分别通过各自校验
- **AND** 复核结论的行 schema 与既有合同完全一致（向后兼容）

#### Scenario: STANDARD 不受影响

- **WHEN** 用户以 STANDARD 模式生成报告
- **THEN** 不调用 AI 会话，enhancementSummary 为空节，无任何增强建议落库
