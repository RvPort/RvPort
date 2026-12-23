## MODIFIED Requirements

### Requirement: KB finding API 必须返回 schema v2 优先结构
KB finding 列表和详情 API SHALL 以 schema v2 的领域结构作为主要返回合同，不再以 v1 扁平字段作为默认合同。

#### Scenario: 分页查询 finding 列表
- **WHEN** 前端分页查询某个项目的 KB finding 列表
- **THEN** 后端 SHALL 返回可分页、可排序、可过滤的记录
- **AND** 每条记录 SHALL 包含用于列表展示的标题、风险等级、类型、来源、位置摘要和报告纳入状态
- **AND** 每条记录 SHALL 包含 v2 `fact` 和 `conclusion` 的有界摘要、occurrenceCount、primaryOccurrenceId 和已有说明、建议、状态等展示字段。截断 SHALL 标明字段。MUST NOT 返回完整 evidence.finding、occurrences 和 evidenceChain
- **AND** 后端 MUST NOT 要求前端依赖 v1 的 `reason`、`suggestion`、`trace` 扁平结构

#### Scenario: 查询 finding 详情
- **WHEN** 前端未指定 detail 查询特定 KB finding 详情
- **THEN** 后端 SHALL 返回完整 v2 finding payload
- **AND** 返回内容 SHALL 包含 `fact`、`conclusion`、`occurrences` 和 `evidenceChain`
- **AND** 返回内容 SHALL 包含真实报告纳入状态；旧节点人工确认字段 SHALL 删除；MUST NOT 动态附加旧 AI 扩展建议，人工复核状态 SHALL 从具体报告草稿读取

#### Scenario: 查询 finding 代码上下文
- **WHEN** 前端查询特定 finding 的代码上下文
- **THEN** 后端 SHALL 使用 v2 primary location 或导入投影位置定位源码
- **AND** 后端 SHALL 返回目标代码行上下各 20 行以内的上下文
- **AND** 返回内容 SHALL 包含每行行号、代码文本和是否高亮
- **AND** 当源码文件不存在或路径越界时 SHALL 返回明确错误

## ADDED Requirements

### Requirement: KB 位置和证据可以独立按需读取
GET /api/findings/{findingId}?detail=SUMMARY SHALL 返回轻量事实、判断、主位置及链头。其 /occurrences 和 /evidence 子资源 SHALL 采用统一分页，默认 1/20，pageSize 范围 1 至 200。

#### Scenario: 位置及证据分页
- **WHEN** 调用方分页获取位置，或按 section 和可选成对 ownerType、ownerId 请求证据
- **THEN** SHALL 按所属版本和原序返回稳定页、total 及可追溯 ID，允许主位置在其他页。section 默认 STEPS，支持 EDGES、BREAKS、PATHS、PROVENANCE、REASONS、CONTEXT、EXTENSIONS、TEXT。不得读取无关明细或全量归档。

#### Scenario: 过滤、权限和空页
- **WHEN** 查询多页、无结果、非法参数或其他项目及不属于该 finding 的 owner
- **THEN** SHALL 在分页前完成授权、过滤及一致计数。合法空页返回空 items，非法参数返回 400 FINDING_QUERY_INVALID，无权或归属不符返回 404，含双语业务说明且不得泄露计数。
