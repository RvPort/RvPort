# KB 扫描失败诊断对接

任务详情 `GET /api/tasks/{taskId}` 的已有 `diagnostics` 字段支持 `schemaVersion=kb-failure-v1`。扫描详情 `GET /api/kb-scans/{scanId}` 的 `summary.failureDiagnostics` 返回同一 attempt 的最终摘要。列表不展开历史诊断，也不读取大型扫描 JSON。

## 失败原因与重试

| reasonCode | 对用户的含义 | 原输入自动重试 |
|---|---|---|
| ANALYSIS_MEMORY_BUDGET_EXCEEDED | 已观察到分配失败，未发布结果 | 否 |
| KB_SCAN_TIMEOUT | 后端执行计时器到期 | 否 |
| KB_SCAN_START_FAILED | 扫描进程无法启动 | 否 |
| KB_SCAN_INPUT_INVALID / KB_SCAN_RULES_INVALID | 输入或规则无效 | 否 |
| KB_SCAN_RESULT_MISSING | 成功退出但缺少结果 | 否 |
| KB_SCAN_RESULT_TOO_LARGE | 超过既有导入限制 | 否 |
| KB_SCAN_RESULT_INVALID | 结果格式/版本错误，或工具投影写入失败 | 否 |
| KB_SCAN_RESULT_IMPORT_FAILED | 导入或最终原子发布失败 | 仅明确瞬态故障且安全回滚后按既有上限 |
| ANALYSIS_PROCESS_TERMINATED | 异常终止，原因未确定 | 否 |
| ANALYSIS_PROCESS_FAILED | 非零退出或工具内部失败 | 否 |

`retryable` 是故障分类，`retryScheduled` 是 worker 的实际决定；后者在决定前为 null，不能把前者展示成“已重试”。`retryDecisionReason` 包含 PENDING、NON_RETRYABLE、RETRY_ALLOWED、ATTEMPTS_EXHAUSTED、TASK_NOT_ACTIVE。`attemptNumber` 和 `maxAttempts` 来自真实任务领取与重试预算，不取自前端或工具参数。

取消、旧租约、上下文失效仍采用原有错误码/状态。137 不是 OOM 的证明，124 不是后端超时的证明。`timedOut` 与真实 `exitCode` 分开记录，未取得退出码时为 null。最后位置不是根因，`diagnosticStatus=UNAVAILABLE/INVALID` 表示诊断证据缺失/无效。

## 展示与历史

使用 `message`/`message_en`、`suggestion`/`suggestion_en`，并按需展开 phase、toolStage、toolDiagnosticCode、异常类型、耗时、限制应用事实及截断信息。源码、规则和输入摘要来自任务固定计划。MemoryError 说明分配失败，不应展示“容器已 OOM”。默认内存预算为 2 GiB，扫描时限为 3 小时。排查超时时以任务保存的实际时限为准，详见[知识库扫描进度说明](kb-scan-progress.md)。

重试领取时清除扫描摘要的前次失败，历史保留在 tool runs 及带 attemptId 的任务日志。旧任务无诊断时返回 null；不得根据旧日志关键字推断原因。失败不发布 findings 或自动报告，最终 findings、扫描成功状态和 tool run 成功状态在同一个围栏事务中提交。

重试决定的诊断、日志及 SSE 事件在任务围栏事务内使用独立保存点；诊断写入失败只回滚该部分，不能阻止任务失败/重试状态落库。无法持久化最终决定时，已有摘要可能仍为 `retryScheduled=null`，应视为决定未采集，不猜测为已调度；实际任务状态始终以任务详情为准。诊断写入失败的安全运维日志仅包含任务、attempt 和原因码。

## 日志与 SSE

复用 `/api/tasks/{taskId}/logs`、`log-increments`、`log-content` 和日志下载。普通 stdout/stderr 仅保存 `KB_OUTPUT bytes=... omitted=true truncated=... incomplete=...`，不下载原始文本。`KB_SCAN_DIAGNOSTIC` 与 `KB_SCAN_RETRY_DECISION` 后是安全白名单 JSON；单个公开摘要小于 8 KiB。

项目 task SSE 的 `task.log` 事件使用 `logExcerpt` 携带紧凑 JSON：taskId、attemptId、diagnosticId、reasonCode、retryScheduled。终态事件照常触发刷新。先持久化再通知；前端收到事件后读取任务或扫描详情，不从 SSE 拼装完整诊断。既有日志和 SSE 权限检查保持不变。

数据库/日志写入不可用时不能承诺完整落库；保留原失败并记录安全运维告警，可得时标记 diagnosticPersistence=PARTIAL。工具被强杀也可能没有内部记录。

协议样例见 [工具夹具](../src/test/resources/kb-diagnostic-v1.json)，工具协议见 [KB Scanner 诊断说明](../../tools/kb-scanner/docs/failure-diagnostics.zh-CN.md)。
