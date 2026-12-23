## Why

知识库扫描在大项目上失败时，任务只返回笼统的执行失败，用户无法区分内存分配失败、超时、启动异常和结果导入失败。本地 vectorscan 同输入复现了约 2 GiB 地址空间预算下的 MemoryError，但工具未输出完整诊断、后端查询链路也未保留原因，导致相同输入被无效重试。

## What Changes

- 建立版本化 KB 失败诊断，从工具进程、真实 task attempt、tool run 到任务详情、扫描摘要和日志保持同一身份及原因。
- 分离超时事实、退出码、内存分配失败及有证据的 OOM；不由 137 或最后处理文件猜测根因。
- 独立、有界采集 stdout/stderr，在持久化前脱敏；结果 JSON 缺失、过大或损坏仍能保留诊断，失败不发布 findings。
- 明确确定性失败不自动重试，仅可恢复基础设施错误沿用现有有界恢复机制；记录实际重试决定，不改动其他任务类型策略。
- 复用任务详情、任务日志、KB 扫描详情和既有 SSE，不新增前端或独立诊断服务；提供中英文说明及对接夹具。
- 与 `tools/kb-scanner` 根下同名 change 联合交付。两边分别维护规格和验收，不跨根同步主规范。

## Capabilities

### New Capabilities

- `kb-scan-failure-diagnostics`: 失败归因、attempt 诊断持久化、有界脱敏采集、查询及重试决定契约。

### Modified Capabilities

- `kb-scan-runtime`: 补全资源失败诊断，明确超时和结果发布边界；纠正进程限额必然保护整个容器的过度保证。

## Impact

- 后端 `KbScanRuntimeService`、`AnalysisFailureDiagnostics`、任务查询/日志及 KB/tool run 持久化、`TaskRetryPolicy`/`TaskWorkerService` 的 KB 分支；必要时新增诊断存储迁移。
- 工具实现归属独立同名 change，本 change 仅消费工具诊断协议，不改工具算法。
- 保持 dev；不修改前端、其他工具、远程或当前用户测试环境。只在独立 Docker/Compose 资源验证并清理。
- 本轮不调整默认 2048 MiB/1800 秒、不做扫描内存优化、排除路径修复、报告 JSON 拆分/分页、源码导入或构建流程修复。它让失败可定位，不承诺大项目本轮一定扫描完成。
- 单元测试覆盖全部新增/修改/复用自有逻辑，Docker 中验收后端整体及受影响模块行/分支至少 90%，保留完整 Compose 和两端协议联调任务。
