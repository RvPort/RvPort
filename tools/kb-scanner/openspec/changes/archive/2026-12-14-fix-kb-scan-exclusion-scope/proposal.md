## Why

Scanner 源码和构建收集器均先递归列出全部文件再过滤，排除目录无法避免遍历成本；两套匹配器还对 ./drivers 给出不同结果。独立 CLI 已证明正确根相对路径能过滤发现，因此本次修复聚焦排除语义一致性、提前剪枝和可验证的范围事实，不将原 DPDK 反馈直接等同于所有过滤均失效。

## What Changes

- 保留 --exclude 目录名和可重复 --exclude-path 相对路径的区别，统一校验、规范化、优先级与确定性匹配；不悄悄支持 glob 或猜测多路径字符串。
- **BREAKING（非法输入校验收紧）**：glob、逗号多路径串或超限集合明确非零退出，不再当作未匹配字面规则继续成功；合法旧 CLI 语义保留。
- 源码与构建收集共享一次可剪枝发现，覆盖当前支持语言、单文件内部入口、隐藏目录、符号链接与路径安全边界。
- 编译数据库和构建关联不得重新引入排除的扫描目标；必要头文件只作为在范围内目标的依赖上下文，不能生成以排除文件为主位置的新发现。
- scan-result.json 继续使用现有 schema 1.0/2.0 投影与固定制品名，通过已有 summary.extensions 命名空间 扩展范围事实、策略版本和有界双语诊断；不新增第二主结果文件。
- 保留 Clang/GCC generated x86 知识集、规则、候选判定和编译器假设边界；不进行 OS、内核、驱动迁移语义分析，目录名 drivers 仅作为路径用例。
- 为每个新增/修改模块登记隔离单元测试，覆盖率整体及受影响模块行/分支至少 90%；补齐真实 CLI、多语言、规模与独立 Compose 联合验收。

## Capabilities

### New Capabilities

- `kb-scanner-exclusion-scope`：统一排除策略、提前剪枝、授权目标和依赖边界、真实统计及规模验收。

### Modified Capabilities

- `kb-scanner-build-selection-analysis`：构建工作区与源码共享发现和排除策略，维持现有安全和静态分析约束。

## Impact

- CLI/adapters/core context、源码/构建 workspace、必要的编译上下文过滤、统计投影，以及对应独立测试与协议文档。
- 同名后端 change 保持既有 HTTP 字段与固定任务身份，负责源码清单剪枝和消费者回归；关联规划位于仓库根相对路径 backend/openspec/changes/archive/2026-12-14-fix-kb-scan-exclusion-scope。
- 不修改后端之外的工具、前端、远程或当前用户测试环境；实施保持现有 API，用户已于 2026-12-14 确认范围收敛。资源上限与全局内存结构留待后续需求。
