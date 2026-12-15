## MODIFIED Requirements

### Requirement: Findings 表必须支持 KB 扫描结果分页审计
数据库 SHALL 将 KB Scanner 输出的每条 finding 保存为独立 `findings` 记录。

#### Scenario: 保存 finding
- **WHEN** 后端导入 `scan-result.json`
- **THEN** 每条 finding SHALL 保存 `project_id`、`scan_run_id`、`source_revision_id`、`rule_id`、`category`、`severity`、`title`、`file_path`、`line_start`、`line_end`、`symbol`、`suggestion`、`fingerprint`、`status` 和 `created_at`
- **AND** `status` SHALL 使用 `DETECTED` 或 `SUPPRESSED`
- **AND** 新格式 SHALL 分表保留受控 scanner evidence、confidence、snippet、trace、condition macros 和 build context，原 evidence 列仅用于旧读。新发现 MUST 约束该列为 SQL NULL，保留版本、扫描器 ID、主位置引用、数量和准入投影
- **AND** `evidence` MUST NOT 保存服务器真实路径、完整 scanner output、明文凭据或完整任务输入快照

#### Scenario: Finding 行号约束
- **WHEN** 创建或更新 finding
- **THEN** `line_start` 和 `line_end` SHALL 在非空时大于 0
- **AND** `line_end` 在非空时 SHALL 大于或等于 `line_start`

#### Scenario: Finding 查询索引
- **WHEN** 创建或维护 `findings` 表
- **THEN** 数据库 SHALL 为 `scan_run_id` 建立索引
- **AND** 数据库 SHALL 为 `project_id, severity` 建立索引
- **AND** 数据库 SHALL 为 `source_revision_id` 建立索引
- **AND** 数据库 SHALL 为 `fingerprint` 建立索引
- **AND** 数据库 SHALL 为 `file_path` 建立索引

## ADDED Requirements

### Requirement: 证据关系按实体和顺序独立存储
新布局 SHALL 将事实、结论、位置、上下文、步骤、边、断点、路径、来源、原因码和扩展逐条保存，按稳定 ID 和原序号关联。不得以一个 JSON 或二进制大字段代替明细关系。

#### Scenario: 同一位置对应多项证据
- **WHEN** 两个不同 occurrence 位于同文件同行且节点包含多个来源和原因
- **THEN** SHALL 完整保留两个位置、节点关系与原始顺序，查询不产生重复组合，跨 finding 引用 SHALL 被拒绝。

#### Scenario: 大标量与历史列
- **WHEN** 匹配文本超过 64 KiB 或扩展含嵌套数组
- **THEN** SHALL 有序分块或按成员分条，保留类型与空值区别。即使只有一个短证据节点也不得内联到新 findings.evidence。

### Requirement: 扩表完成后必须迁移旧业务数据
Liquibase 扩表后后端 SHALL 自动发现并分批迁移旧扫描、当前及历史报告、草稿、输入、确认和相关投影，记录格式、状态、租约、来源版本、计数、游标与安全错误。MUST NOT 仅提供新旧双读而不搬迁。

#### Scenario: 升级已有数据
- **WHEN** 数据库含旧 evidence、旧 manifest、AI 和人工条目、多版确认及迁移标记
- **THEN** SHALL 先拆出扫描事实，再固定各报告当时数据，保留业务 ID、审计、已有制品和处置，按实体校验摘要、顺序、关联及数量后原子切换。空库与重复启动不得重复生成。

#### Scenario: 并行重启或在途写入
- **WHEN** 两实例竞争同一单元、批次中断、有活动任务或迁移期间发生复核、确认和回滚
- **THEN** SHALL 使用租约与版本复检，按成功检查点恢复，跳过在途任务并在终态补扫，源发生变化则重新处理。旧任务不能切换新版本。

#### Scenario: 数据异常与回退
- **WHEN** 个别来源无法可靠还原或校验失败
- **THEN** SHALL 隔离该实体并提供诊断和重试，保留原读取路径，继续处理其他数据。不得删除原数据、重跑 AI 或将后续新写退回过期快照。
