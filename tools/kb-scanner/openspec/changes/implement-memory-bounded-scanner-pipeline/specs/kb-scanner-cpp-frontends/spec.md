## MODIFIED Requirements

### Requirement: Clang 增强必须安全、可选且逐 TU 降级
存在有效 compilation context 时，Frontend SHALL 使用版本匹配的 libclang detailed preprocessing record 补充项目源码中的宏定义、宏展开、include 和稳定可得的语义 Evidence；Clang 增强 MUST NOT 替代 Tree-sitter baseline。

#### Scenario: Clang 增强成功
- **WHEN** translation unit 的安全参数足以让 libclang 完成解析
- **THEN** Frontend SHALL 产生带 Clang producer/version 和 compilation context identity 的增强 Evidence
- **AND** Evidence location SHALL 限于 workspace 内项目源码

#### Scenario: 单个 translation unit 失败
- **WHEN** 缺失头文件、参数不兼容或 libclang diagnostic 使一个 TU 无法完整分析
- **THEN** Frontend SHALL 记录该 TU 的 partial Diagnostic 并继续其他 TU
- **AND** 已产生的 Tree-sitter Evidence MUST NOT 被删除

#### Scenario: 文件没有 compilation context
- **WHEN** 文件没有匹配命令且无安全构建或显式目标上下文，或已关闭推断且没有匹配命令
- **THEN** Frontend SHALL 跳过 Clang 并保留 Tree-sitter 基线和按需宏分析

#### Scenario: 无数据库但存在受限参数
- **WHEN** auto 模式存在作用域明确的安全构建参数或显式目标参数
- **THEN** SHALL 仅对相关 TU 按需获取轻量预处理事实，记录推断来源，禁止由缺失记录推断不可达

#### Scenario: 未知游标或区域语法错误
- **WHEN** 游标不受支持、缺头或 Tree-sitter 局部恢复失败
- **THEN** SHALL 限定受影响范围，保留原始候选并用独立指令栈核对常量分支，只有已证明的宏值可用于有界重解析
