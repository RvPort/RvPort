## MODIFIED Requirements

### Requirement: KB 扫描运行时必须逐条导入 schema v2 finding
KB 扫描结果导入 SHALL 基于 v2 finding 的 `fact`、`conclusion`、`occurrences` 和 `evidenceChain` 建立查询投影。

#### Scenario: 导入带主位置的 finding
- **GIVEN** v2 finding 包含 `fact.primaryLocation`
- **WHEN** 后端导入扫描结果
- **THEN** 后端 SHALL 将 `conclusion.severity` 投影为风险等级
- **AND** 后端 SHALL 将 `conclusion.title` 投影为标题
- **AND** 后端 SHALL 将 `fact.kind` 和 `conclusion.findingType` 投影为来源与类型
- **AND** 后端 SHALL 将 `fact.primaryLocation.file`、起始行和结束行投影到可查询字段
- **AND** 后端 SHALL 以可关联的结构化关系保存完整脱敏 v2 finding 语义，包括主位置、事实、结论、全部位置、链与扩展。新版本 findings.evidence MUST 为 SQL NULL

#### Scenario: 导入缺少主位置的 finding
- **GIVEN** v2 finding 没有 `fact.primaryLocation`
- **WHEN** 后端导入扫描结果
- **THEN** 后端 SHALL 保留该 finding
- **AND** 位置投影字段 MAY 为空
- **AND** 完整脱敏 v2 finding SHALL 仍可从固定关系还原，不得虚构主位置，已有位置回退规则保持不变

#### Scenario: 导入结构化 diagnostics
- **GIVEN** v2 扫描结果包含结构化 diagnostics
- **WHEN** 后端保存扫描摘要和 artifact metadata
- **THEN** 后端 SHALL 保留 diagnostics 的结构化内容或可审计摘要
- **AND** 后端 SHALL NOT 假设 diagnostics 是字符串数组
