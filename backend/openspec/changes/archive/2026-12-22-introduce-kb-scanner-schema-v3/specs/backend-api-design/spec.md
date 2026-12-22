## MODIFIED Requirements

### Requirement: KB finding API 必须返回 schema v2 优先结构
KB finding 列表和详情 API SHALL 以 schema v2 的领域结构作为主要返回合同，V3 SHALL 显式标注版本和按需定位能力，有界分页返回证据。

#### Scenario: 分页查询 finding 列表
- **WHEN** 前端分页查询某个项目的 KB finding 列表
- **THEN** 后端 SHALL 返回可分页、可排序、可过滤的记录
- **AND** 每条记录 SHALL 包含用于列表展示的标题、风险等级、类型、来源、位置摘要和报告纳入状态
- **AND** 每条记录 SHALL 包含 v2 `fact` 和 `conclusion` 的有界摘要、occurrenceCount、primaryOccurrenceId 和已有说明、建议、状态等展示字段。截断 SHALL 标明字段。MUST NOT 返回完整 evidence.finding、occurrences 和 evidenceChain
- **AND** 后端 MUST NOT 要求前端依赖 v1 的 `reason`、`suggestion`、`trace` 扁平结构

#### Scenario: 查询 finding 详情
- **WHEN** 前端未指定 detail 查询 V2 的 KB finding 详情
- **THEN** 后端 SHALL 返回完整 v2 finding payload
- **AND** 返回内容 SHALL 包含 `fact`、`conclusion`、`occurrences` 和 `evidenceChain`
- **AND** 返回内容 SHALL 包含真实报告纳入状态；旧节点人工确认字段 SHALL 删除；MUST NOT 动态附加旧 AI 扩展建议，人工复核状态 SHALL 从具体报告草稿读取

#### Scenario: 查询 finding 代码上下文
- **WHEN** 前端查询特定 finding 的代码上下文
- **THEN** 后端 SHALL 使用 V2 主位置、V3 清单位置或导入投影位置定位源码
- **AND** 后端 SHALL 返回目标代码行上下各 20 行以内的上下文
- **AND** 返回内容 SHALL 包含每行行号、代码文本和是否高亮
- **AND** 当源码文件不存在或路径越界时 SHALL 返回明确错误

#### Scenario: V3 查看详情
- **WHEN** 前端打开 V3 详情、分页选择出现位置或步骤
- **THEN** SHALL 返回有界摘要、原序分页和定位能力，按授权获取原版本源码。不得返回完整共享字典。

### Requirement: KB artifact 下载 API 必须支持 schema v2 结果
KB 扫描 artifact 下载 API SHALL 按原任务版本返回 V2 或 V3 的 JSON 和 HTML 报告。

#### Scenario: 下载 schema v2 JSON
- **WHEN** 用户请求下载 V2 扫描 JSON artifact
- **THEN** 后端 SHALL 返回 scanner 产生的 schema v2 `scan-result.json`
- **AND** Content-Type SHOULD 与 JSON 内容匹配

#### Scenario: 下载 schema v2 HTML
- **WHEN** 用户请求下载 V2 扫描 HTML artifact
- **THEN** 后端 SHALL 返回 scanner 产生的 HTML 报告
- **AND** 下载内容 SHALL 与当前任务 artifact 绑定

#### Scenario: V3 历史下载
- **WHEN** 切回 V2 后用户下载此前的 V3 扫描
- **THEN** SHALL 按权限返回固定脱敏制品和相应版本，标明需要固定源码，不得动态改写成新版本。
