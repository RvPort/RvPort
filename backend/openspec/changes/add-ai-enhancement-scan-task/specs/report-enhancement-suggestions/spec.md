## ADDED Requirements

### Requirement: 独立增强扫描任务的建议来源

`AI_ENHANCE_SCAN` 任务 SHALL 以同一建议表落库（来源字段区分任务类型）；verdict 枚举 SHALL 扩展 `INSERT`（技能新增 finding 的插入建议，附完整 v2 finding JSON）；INSERT 建议经人工确认后 SHALL 作为新报告条目插入（origin 标注增强来源），推翻则不插入。

#### Scenario: INSERT 建议确认插入

- **WHEN** 用户在工作台确认一条 INSERT 建议
- **THEN** 对应 v2 finding 作为新报告条目插入 report_review_items，建议行转 ACCEPTED 并记录 decided_by

#### Scenario: INSERT 建议推翻

- **WHEN** 用户推翻一条 INSERT 建议
- **THEN** 不插入任何条目，建议行转 OVERTURNED
