# KB 扫描失败诊断契约 v1

本文件为两个同名 change 的联合对接依据。所有路径按仓库根解释，工具实现归属 `tools/kb-scanner`，后端实现归属 `backend`。不更改 findings 或 scan-result.json 版本。

## 工具 stderr 协议

每条记录为 `RVPORT_KB_DIAGNOSTIC ` 加单行 UTF-8 JSON，以换行终止。单条最多 16 KiB，一次执行最多 32 条、合计 64 KiB；为最终 fatal 摘要预留容量，不因 warning 用满而丢失终态。不输出逐文件事件风暴。后端注入 `KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID`，独立 CLI 可缺省。

| 字段 | 语义 |
|---|---|
| schemaVersion | 固定 `kb-diagnostic-v1` |
| attemptId | 有环境注入时回显合法 UUID，缺省 null；后端以真实 context 核对 |
| code / severity / stage | 稳定工具码、INFO/WARNING/ERROR/FATAL、实际工具阶段 |
| message / message_en | 安全模板的中英文说明，不复制异常 repr、源码或原命令 |
| exceptionType | 可选白名单异常类型；MemoryError 保留，未知类型归 OTHER |
| elapsedMs | 可得时使用单调时钟，不伪造持续时间 |
| memory | configuredLimitMib、applied（true/false/未知）、effectiveAddressSpaceLimitBytes；不是 RSS 限制 |
| lastObservedFile / processedFiles / totalFiles | 可得时填入；相对路径，不代表出错文件，不增加全树重扫 |
| truncated / diagnosticIncomplete | 截断与缺失事实，不能默认为完整 |

保留工具 `pipeline.memory-budget-exceeded` 码作为兼容标识，但用户说明为“发生内存分配失败”，并呈现限制应用事实，不能单凭该码断言容器 OOM。其他最小分类包含 input-invalid、rules-invalid、frontend-failed、output-write-failed、internal-error；映射通过两端协议夹具和分类单元测试冻结。无 Python 执行机会的信号终止可以没有记录。

## 后端分类

| reasonCode | 必要证据 | 相同输入自动重试 |
|---|---|---|
| ANALYSIS_MEMORY_BUDGET_EXCEEDED | 当前 attempt 合法结构化内存诊断/MemoryError 类型 | 否 |
| KB_SCAN_TIMEOUT | 后端实际计时器到期 | 否 |
| KB_SCAN_START_FAILED | 本次进程启动失败，安全异常分类 | 否 |
| KB_SCAN_INPUT_INVALID / KB_SCAN_RULES_INVALID | 显式校验或工具合法诊断 | 否 |
| KB_SCAN_RESULT_MISSING | 退出成功但应有结果缺失 | 否 |
| KB_SCAN_RESULT_TOO_LARGE | 实际结果字节数超出配置限制 | 否 |
| KB_SCAN_RESULT_INVALID | JSON/版本/结构验证失败 | 否 |
| KB_SCAN_RESULT_IMPORT_FAILED | 后端导入失败；附数据库原因分类，不返回原 SQL/数据 | 仅明确瞬态连接/事务失败且发布已安全回滚时，按既有上限 |
| ANALYSIS_PROCESS_TERMINATED | 真实非正常终止事实，不能只据 137 标记 OOM | 否；worker 丢失恢复走原租约流程 |
| ANALYSIS_PROCESS_FAILED | 非零退出，证据不足以细分或明确工具内部异常 | 否 |

取消、旧租约、发布围栏沿用现有状态和错误码，不能改写为上表中的失败。基础设施恢复不另加内部重试，maxAttempts 沿用现有配置，响应显示实际 attempt。timeout 原因优先于终止后的信号退出；已经请求的取消优先于 timeout。

## API 映射

- `GET /api/tasks/{taskId}`：保留 errorCode/errorMessage，扩展已有 diagnostics 字段以返回 KB 摘要；不改变报告 AI 对象。
- KB 扫描现有详情 `summary.failureDiagnostics`：与任务对应 attempt 的摘要一致；保留旧 summary 内容、结果历史和原状态。
- `/api/tasks/{taskId}/logs`、`log-increments`、`log-content` 及现有下载：复用脱敏有界日志，明确 attemptId/toolRunId 和截断。一次读取不得加载整个扫描 JSON。旧日志接口若无 attempt 字段则可选扩展，不新增独立日志服务。
- 项目/任务 SSE：复用既有事件类型和刷新机制，传 taskId/attemptId/diagnosticId 及紧凑终态/重试决定，不推送正文日志。事件后查询不能读取到另一 attempt 的错误摘要。
- 所有详情、计数、日志和下载执行项目权限验证；列表维持现有分页，诊断缺失不使旧任务查询失败。

示例（用于字段语义；UUID 仅为夹具，不是线上记录）：

```json
{
  "schemaVersion": "kb-failure-v1",
  "diagnosticId": "00000000-0000-4000-8000-000000000001",
  "taskId": "00000000-0000-4000-8000-000000000002",
  "attemptId": "00000000-0000-4000-8000-000000000003",
  "attemptNumber": 1,
  "scanId": "00000000-0000-4000-8000-000000000004",
  "toolRunId": "00000000-0000-4000-8000-000000000005",
  "sourceRevisionId": "00000000-0000-4000-8000-000000000006",
  "reasonCode": "ANALYSIS_MEMORY_BUDGET_EXCEEDED",
  "phase": "SCAN",
  "toolStage": "frontend",
  "toolDiagnosticCode": "pipeline.memory-budget-exceeded",
  "exceptionType": "MemoryError",
  "exitCode": 2,
  "timedOut": false,
  "elapsedMs": 332400,
  "configuredMemoryLimitMib": 2048,
  "memoryLimitApplied": true,
  "effectiveAddressSpaceLimitBytes": 2147483648,
  "timeoutSeconds": 1800,
  "resultAvailable": false,
  "evidenceSource": "TOOL_PROTOCOL",
  "diagnosticStatus": "AVAILABLE",
  "message": "扫描发生内存分配失败，本次未发布扫描结果。",
  "message_en": "The scan encountered a memory allocation failure; no result was published.",
  "suggestion": "请检查扫描范围及内存预算，调整后重新发起任务。",
  "suggestion_en": "Check the scan scope and memory budget, then start a new task after adjustment.",
  "retryable": false,
  "retryScheduled": false,
  "retryDecisionReason": "NON_RETRYABLE",
  "outputTruncated": false
}
```

瞬态错误只在 worker 做出真实决定后填写 retryScheduled；进行中决策为 null/PENDING，不能提前声称已重试。可选工具版本、固定规则/inputPlan 摘要来自任务已绑定事实，未知为 null。exitCode 无法读取时为 null，不能用合成 124 代替。lastObservedFile 必须在展示说明中标明“最后观察位置，非根因定位”。旧历史缺失使用 null 或 `diagnosticStatus=UNAVAILABLE`。

## 大小与安全

每路普通输出仅保留字节计数和 omitted=true，不保存首尾正文；超过 256 KiB 标记截断、任务摘要最多 8 KiB，固定数量与字节上限同时校验；输出洪泛不能增加 JVM 保留量。机器记录解析在截断的普通日志之外独立进行，仍受单条/累计上限。日志、对象存储、SSE 和数据库写入前均不得含真实凭据、源码正文、宿主绝对路径或原 SQL。完整 findings 不进入诊断，错误上下文不能为了展示而读入数百 MB 主结果。

## 联调夹具与验收矩阵

实施提供小型可公开夹具：内存分配失败、后端超时、退出 124 非超时、137 无 OOM 证据、启动失败、普通解析失败、无输出、损坏/巨大结果、旧工具、截断/洪泛/跨块密钥、取消、失去租约、瞬态导入恢复、重复消息、诊断写入故障、权限拒绝、成功扫描。两根消费同一版本定义，各自拥有本模块的断言；测试不使用用户数据库或真实模型/SSH。

## 已实施的存储和事件约定

不新增表。扫描 `summary.failureDiagnostics` 为最新摘要，`tool_runs.summary.failureDiagnostics` 和带 attempt 的任务日志保留历史；领取下一次 attempt 时清空扫描摘要中的旧诊断。最终重试决定在 worker 围栏事务内同时更新外层摘要和嵌套诊断，再追加项目 `task.log` 事件，事件 `logExcerpt` 是只含 taskId、attemptId、diagnosticId、reasonCode、retryScheduled 的小型 JSON。既有终态事件继续驱动前端刷新。

公开协议夹具：`backend/src/test/resources/kb-diagnostic-v1.json` 与 `tools/kb-scanner/tests/fixtures/failure-diagnostics/protocol.json` 内容相同。诊断摘要为 `kb-failure-v1`，不以工具传入身份替换服务器身份。不提供原始 stderr 下载；现有日志下载得到的是相同的安全摘要。

`phase=PUBLISH` 表示最终原子发布；其瞬态事务失败使用 `KB_SCAN_RESULT_IMPORT_FAILED`。源码/规则/上下文校验已有专用原因码继续保留。工具 `output-write-failed` 映射为 `KB_SCAN_RESULT_INVALID`，通过 toolDiagnosticCode/toolStage 区分投影写入和后端 JSON 校验。未知旧工具退出只返回进程事实，diagnosticStatus=UNAVAILABLE，不读取整个旧扫描结果。

内存优化另行处理：本轮不改变默认 2048 MiB、默认 1800 秒、扫描算法或资源设置策略。MemoryError 是分配失败的证据，不证明 RSS 达到阈值，也不证明容器 OOM。
