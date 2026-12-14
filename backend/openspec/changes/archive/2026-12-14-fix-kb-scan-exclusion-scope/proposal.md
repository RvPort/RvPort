## Why

Scanner 排除发生在全量枚举之后，两套文件收集器规则不一致；后端也在生成清单时进入排除子树。用户已明确本轮保持现有 API，专注 Scanner 功能和后端清单剪枝。

## What Changes

- 保持 KbScanRequest、KbScanInput、inputPlan、摘要版本和 API 字段不变；excludePaths 仍是项目根相对精确路径。
- 后端在进入排除目录或 PATHS 外子树前剪枝，使用紧凑目录补集传给已有 --exclude-path。
- 保留源码安全校验、清单预算、固定输入重试/恢复与历史读取；不在导入后静默过滤发现。
- 补齐现有参数校验异常的 HTTP 400 映射，避免非法排除路径变成 500；不改变请求接收规则或字段。
- 通过已有 coverage/summary 扩展容器和诊断记录真实目录统计，未知子树文件数不补零，不新增必需协议字段。
- 工具保留原 CLI --exclude 与 --exclude-path，各自修正统一匹配与发现；前端目录名框合并问题不在本轮修复。
- 单测、至少 90% 行/分支覆盖率、大型子树及独立完整 Compose 验收保留；不修改资源上限或整体内存架构。

## Capabilities

### New Capabilities

- `kb-scan-exclusion-scope`：既有精确范围下的清单剪枝、真实统计与联合验收。

### Modified Capabilities

- `kb-scan-runtime`：多语言清单的剪枝和未知覆盖口径。

## Impact

- 主要修改 KbSourceInventory 及必要运行时统计消费；请求 DTO、共享输入计划和其他分析器只做不变性回归。
- 同名工具 change 负责实际匹配、解析目标和制品。两个根各自管理任务/验证/同步/归档。
- 保持 dev；仅后端和 KB Scanner，无前端、其他工具、远程或当前用户部署修改。
