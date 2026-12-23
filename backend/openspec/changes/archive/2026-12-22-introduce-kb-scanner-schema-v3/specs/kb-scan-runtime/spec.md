## MODIFIED Requirements

### Requirement: KB 扫描运行时必须使用 schema v2
KB 扫描任务 SHALL 缺省显式请求 2.0，受控启用 3.0 后按冻结版本执行，严格验证实际结果版本。

#### Scenario: 成功运行 schema v2 扫描
- **WHEN** 后端执行冻结为 2.0 的知识库扫描任务
- **THEN** 扫描命令 SHALL 包含 `--schema-version 2.0`
- **AND** 后端 SHALL 读取 `scan-result.json` 中的 `schemaVersion`
- **AND** 当版本为 `2.0` 时 SHALL 继续导入 finding、保存 artifact 并完成任务
- **AND** 保存的扫描结果 artifact SHALL 标记为 schema v2

#### Scenario: 拒绝不匹配的结果
- **WHEN** `scan-result.json` 缺失 `schemaVersion` 、版本不受支持或与任务冻结值不一致
- **THEN** 后端 SHALL 将任务标记为失败
- **AND** 错误信息 SHALL 明确说明 KB Scanner 结果版本不兼容
- **AND** 后端 SHALL NOT 按旧 v1 DTO 继续导入 finding

#### Scenario: 启用 V3 或回滚
- **WHEN** 任务按 3.0 创建，随后配置回退到 2.0
- **THEN** 该任务及重试 SHALL 显式请求 3.0，成功只发布 3.0 结果，新任务使用 2.0。

### Requirement: KB finding 必须支持代码上下文读取
后端 SHALL 为单个 finding 提供代码上下文读取能力，用于前端展示源码片段并高亮 finding 命中行，V3 SHALL 支持同一发现的出现位置与跨文件证据步骤。

#### Scenario: 读取 finding 代码上下文
- **WHEN** 用户查询 finding 代码上下文
- **THEN** 后端 SHALL 使用 finding 所属 `source_revision_id` 定位源码工作副本
- **AND** 后端 SHALL 使用 finding 保存的相对 `file_path` 定位源码文件
- **AND** 后端 SHALL 返回实际读取的起始行、结束行、命中起始行、命中结束行和逐行代码内容
- **AND** 每行代码 SHALL 标记是否属于 finding 命中行范围，便于前端高亮

#### Scenario: 防止路径逃逸
- **WHEN** 后端根据 finding `file_path` 定位源码文件
- **THEN** 后端 SHALL 使用统一服务器路径安全工具校验源码工作副本边界
- **AND** 后端 MUST NOT 允许绝对路径、`..` 路径段、normalize 后越界路径或符号链接逃逸读取工作副本之外的文件
- **AND** 失败响应 MUST NOT 暴露服务器真实路径

#### Scenario: 控制上下文大小
- **WHEN** 用户查询 finding 代码上下文
- **THEN** 后端 SHALL 固定返回命中代码起始行之前最多 20 行和命中代码结束行之后最多 20 行
- **AND** 后端 SHALL 在响应中返回 `contextBefore=20`、`contextAfter=20` 与实际起止行
- **AND** 当源码文件开头或结尾不足 20 行时，后端 SHALL 返回实际可用行数
- **AND** 后端 MUST NOT 允许客户端通过参数扩大代码上下文范围

#### Scenario: 不同文件的定义
- **WHEN** 用户选中头文件中的宏定义且当前项目源码已更新
- **THEN** SHALL 按该发现的扫描版本、成员关系和清单摘要取固定头文件，拒绝越权、摘要不符、路径逃逸及用最新文件替换。

### Requirement: KB 扫描结果必须继续支持报告纳入状态
schema V2 或 V3 finding 导入后 SHALL 按 kb-candidate-v1 自动提供报告候选及输入预览，保留真实报告纳入状态；用户确认、排除与加入 SHALL 在报告复核草稿中进行，不增加 KB 节点人工确认门禁，不回写原始 finding 事实。

#### Scenario: 新 finding 进入报告候选
- **WHEN** V2 或 V3 finding 被导入
- **THEN** 后端 SHALL 按 kb-candidate-v1 生成或刷新报告候选资格，保留未知项并排除明确不适用项和纯提示
- **AND** 列表接口 SHALL 能返回该 finding 是否已纳入报告
- **AND** 用户后续手动排除或加入 SHALL 作用于具体报告复核草稿并保留审计，不改变原始 finding 或复活新扫描已明确排除的候选
