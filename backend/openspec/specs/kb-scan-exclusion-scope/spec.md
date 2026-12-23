## Purpose

定义知识库扫描在现有 HTTP API 下的精确排除路径、源码清单提前剪枝、固定输入身份、范围统计及报告消费约束，并明确联合工具验证和历史记录保护边界。

## Requirements

### Requirement: 排除修复必须保持现有后端 API
后端 SHALL 保持请求 DTO、队列输入、inputPlan 及摘要身份不变，excludePaths 继续表示固定根相对精确路径。MUST NOT 新增目录名请求字段、推断旧数组来源或扩大 drivers 到任意层级。工具 CLI 既有两种规则语义 SHALL 独立保留。

#### Scenario: 原请求直接生效
- **WHEN** 现有客户端传 excludePaths=["drivers"]
- **THEN** SHALL 排除根下 drivers 子树，保留 lib/drivers，不要求前端变更

#### Scenario: 旧任务恢复
- **WHEN** 已有任务重试或恢复
- **THEN** SHALL 使用原固定输入与摘要，不升级身份或重写历史报告

#### Scenario: 非法排除路径
- **WHEN** 创建扫描的现有参数解析器拒绝越界路径或非法扫描选项
- **THEN** SHALL 返回 400 KB_SCAN_OPTIONS_INVALID 及不回显原输入的双语说明，不创建任务或扫描记录；基线确认的原错误映射不变

### Requirement: 源码清单必须提前剪枝且保持安全边界
后端 SHALL 在进入排除目录或 PATHS 范围外子树前剪枝，以目录级补集约束 Scanner；排除优先于选中，SHALL 保留必要祖先与非排除同名前缀。MUST NOT 依赖全量子文件列表或剪枝后再统计其内容。源码物化与安全校验约束不变。

#### Scenario: 超大排除目录
- **WHEN** 授权源码只有 1000 文件，排除目录含 100000 文件
- **THEN** 清单 SHALL 不进入排除子树，子文件不占 manifest 条目预算，最终授权集合保持一致

#### Scenario: 链接与范围补集
- **WHEN** 遍历遇到未排除符号链接、越界对象或最终派生 argv 超限
- **THEN** SHALL 沿用安全拒绝或明确有界错误，不跟随越界链接、不忽略排除规则，不静默扩大范围

### Requirement: 排除范围必须贯穿工具增强及报告消费
后端 SHALL 保存与固定输入一致的工具范围事实，保证排除目标不会通过编译数据库或结果导入重新进入独立发现集合；依赖读取 SHALL 与独立目标区分。MUST NOT 通过静默删除导入 findings 替代 Scanner 正确执行。

#### Scenario: 编译数据库含排除 TU
- **WHEN** 固定增强制品同时包含范围内和排除 TU
- **THEN** SHALL 仅为授权目标产生独立解析和命令发现，必要依赖缺口保持真实，范围不符不得以导入后删除发现掩盖

#### Scenario: 生成报告
- **WHEN** 报告选择含排除范围的新扫描
- **THEN** 来源快照和 AI 输入 SHALL 保留固定范围与缺失证据，不把排除文件当作已审计无问题；历史报告不回写

### Requirement: 范围统计必须区分清单执行与未知分母
后端 SHALL 保留有版本和 producer 的真实目录/文件/执行计数，通过已有 coverage/summary 扩展容器保留可选范围信息。被剪枝子树文件数 SHALL 为未知，不得估算或补零。说明 SHALL 双语、有界、脱敏。

#### Scenario: 排除全部目标
- **WHEN** 合法请求最终没有授权扫描文件
- **THEN** SHALL 允许合法空结果并记录 EMPTY_SCAN_SCOPE，不宣称全项目安全；主动排除本身不强制 PARTIAL

#### Scenario: 统计缺失或部分失败
- **WHEN** 工具不能提供执行计数或枚举失败
- **THEN** SHALL 使用 null/false 和完整性标记，不用计划数代替执行数；旧结果缺少新对象时 SHALL 表达未知

### Requirement: 联合验收必须覆盖真实范围及默认质量门槛
两个独立根 SHALL 各完成隔离 Docker 单测与整体/受影响模块至少 90% 行和分支覆盖；统计包含未加载自有代码。SHALL 完成共享向量、规模、真实 CLI、完整独立 Compose 与 API 验收，清理临时资源。

#### Scenario: 可交付状态
- **WHEN** 申请完成实施
- **THEN** SHALL 提供实际命令、源码/镜像身份、单测与覆盖率报告、剪枝计数、性能对照、权限/历史/恢复验证及清理记录
- **AND** MUST NOT 以集成结果代替单测、修改前端/远程/当前测试环境或声称未复现 DPDK 故障已经消失
