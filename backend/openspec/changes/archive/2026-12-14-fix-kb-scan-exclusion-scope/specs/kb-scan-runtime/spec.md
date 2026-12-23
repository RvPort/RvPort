## MODIFIED Requirements

### Requirement: KB 源码独立运行必须保留多语言范围与输入身份
后端 SHALL 承接已合并多语言字符串及sourceArch透传，默认c,cpp/x86不变，不以专项C/C++过滤器裁剪KB；固定语言、架构和范围供执行、latest、报告与审计使用。KB SHALL 保持既有精确路径输入与固定身份；清单 SHALL 在进入子树前剪枝，已枚举文件、跳过目录和实际执行统计分开，不能伪造未枚举子树的文件总数。

#### Scenario: 混合工程无构建
- **WHEN** 请求language=c,rust,go,java,python,asm且无构建数据库
- **THEN** SHALL 按固定工具支持能力扫描所选语言，逐语言保留候选和覆盖；不能要求其他语言生成C/C++ TU或编译数据库。

#### Scenario: 纯非C工程
- **WHEN** 固定源码只有所选受支持的非C语言
- **THEN** KB SHALL 可执行并保留合法结果，专项只返回自身未支持范围或合法无法判定结果，不伪造完整零风险。

#### Scenario: 请求规范化与恢复
- **WHEN** KB请求为空缺省、已支持别名或合法多语言组合，任务随后恢复
- **THEN** SHALL 保留既有默认与别名语义，记录规范化策略及显式未知架构回退假设；恢复使用固定输入，不读取新的全局语言或架构配置替换原输入。

#### Scenario: 剪枝后的覆盖口径
- **WHEN** 用户规则排除一个大目录
- **THEN** SHALL 保留真实已枚举 manifest 与跳过目录统计，不进入子树补齐 EXCLUDED 子文件记录
- **AND** knownSourceFileCount SHALL 仅表示已知清单文件，denominatorKnown SHALL 保持未知；不能将该范围解释为整个工程已经分析
