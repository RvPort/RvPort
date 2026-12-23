# 知识库扫描排除范围

本次修复保留 HTTP API、任务输入和输入摘要版本，不新增请求字段。`POST /api/projects/{projectId}/kb-scans` 的 `excludePaths` 仍为固定源码根的精确相对路径。

```json
{"excludePaths":["drivers","doc"],"scanScope":{"mode":"ALL"}}
```

该请求排除根下 `drivers/` 与 `doc/` 子树，保留 `lib/drivers/`。压缩包若保留 `dpdk/` 顶层目录，须使用 `dpdk/drivers`；后端不会静默更换根。`scanScope.mode=PATHS` 时，选择范围与排除取交集，排除优先。

工具现有 `--exclude drivers,doc` 表示任意层级目录名；`--exclude-path drivers` 表示根相对精确路径。后端继续传空 `--exclude` 和重复 `--exclude-path`。前端若将目录名输入合并进 `excludePaths`，它仍得到精确路径语义；本轮未修改前端，也未增加目录名 API。

## 执行与范围

后端源码清单和 Scanner 都在目录入口剪枝，不再枚举排除目录的全部后代再过滤。PATHS 范围外的目录以紧凑目录补集传给 Scanner，避免每个子文件占用参数预算；超出既有有界范围时明确失败，不能静默扩大扫描范围。

Scanner 的源码和构建文件共用一次发现，编译数据库中范围外的 TU 不再成为解析目标或编译选项发现。范围内源码所必需的头文件仍可作为上下文读取；依赖读取不等于将该头重新列入独立扫描目标，缺失依赖继续保留不确定性。

导入安全检查不因排除而放宽。此修复仅优化扫描发现和后端清单，不改变完整源码物化，也不处理整体内存架构。

## 结果读取

扫描详情和 latest 的既有 `summary.coverage.scanScope` 提供后端清单统计：

- `producer=backend-source-inventory-v1`、`visitedDirectoryCount`、`enumeratedFileCount`、`prunedDirectoryCount`。
- `prunedDirectoryExamples` 最多 16 项相对目录，`prunedExamplesOmittedCount` 表示省略项。
- `excludedDescendantFileCount=null`、`analyzedFileCount=null`、`denominatorKnown=false`：排除后代未遍历，不能报告已分析或排除的虚构文件数。
- 空计划提供 `reasonCodes=["EMPTY_SCAN_SCOPE"]`；`message` / `message_en` 解释统计限制。零发现不证明全项目无问题。

工具 JSON 的 `summary.extensions["org.rvport.kb-scanner.scan-scope"]` 包含工具实际发现计数、规则摘要及 `limitation` / `limitation_en`。这属于现有可扩展摘要容器的可选数据；旧结果可以没有此扩展，不增加必需握手或回填历史结果。后端和工具计数的分母不同，不能相加或视为完成进度。

任务查询、项目 SSE、权限和历史读取沿用现有流程。SSE 通知任务/项目变化后重新读取 overview、latest 或扫描详情；不新增 SSE 事件或将整个范围清单塞进事件。

## 错误及验收入口

HTTP 非法路径沿用现有分析输入校验，补齐 `400 KB_SCAN_OPTIONS_INVALID` 映射，不创建任务。该错误提供中文 `message` 和 `details.messageEn`，不回显原始路径。此前 `../bad` 被解析器拒绝后落入通用 500；本次只修复 HTTP 错误映射，合法输入、身份算法和自动基线链的原错误语义保持不变。工具非法规则通过已有 `input-invalid` 诊断及 `KB_SCAN_INPUT_INVALID` 后端分类表达；清单或派生参数超限在清单层使用 `ANALYSIS_SOURCE_MANIFEST_LIMIT_EXCEEDED`，任务层沿用不可重试的 `KB_SCAN_INPUT_INVALID` 分类；不增加新的 API 错误壳。

共享语义向量为 `src/test/fixtures/kb_exclusion_vectors.json`，真实 API 夹具为 `src/test/fixtures/kb_exclusion_acceptance.py`。夹具仅连接独立 Compose 网络中的 `http://backend:8080`，需全新数据库、专用账号和 `/out` 输出目录；不得在用户部署中运行。

[后端验收记录](../openspec/changes/archive/2026-12-14-fix-kb-scan-exclusion-scope/verification.md)与[工具验收记录](../../tools/kb-scanner/openspec/changes/archive/2026-12-14-fix-kb-scan-exclusion-scope/verification.md)记录当前验证证据。工具 CLI 两种语义分别验收，HTTP 验收仅使用现有精确路径字段。
