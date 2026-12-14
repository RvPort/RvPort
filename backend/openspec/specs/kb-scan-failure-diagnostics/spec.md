## Purpose

定义知识库扫描失败诊断的身份、分类、安全采集、重试、事务保护及权限查询合同。确保无完整扫描结果时仍能提供可追溯的双语原因，区分资源限制与未知终止事实，并约束任务、日志和项目事件之间的一致性。

## Requirements

### Requirement: KB 失败必须拥有真实 attempt 关联的结构化诊断
后端 SHALL 将失败原因关联到真实 projectId、taskId、attemptId、attemptNumber、scanId、可空 toolRunId 和固定源码身份；SHALL 使用版本化 `kb-failure-v1`，包含中英文原因/建议、phase、已知工具阶段/异常类型、耗时/实际配置、真实退出码或 null、是否超时、证据来源、诊断完整性和 resultAvailable=false。

#### Scenario: 无结果文件的内存失败
- **WHEN** 当前 attempt 工具输出合法结构化 MemoryError 诊断且非零退出，没有 scan-result.json
- **THEN** SHALL 返回 ANALYSIS_MEMORY_BUDGET_EXCEEDED，保存工具码和预算应用事实，不将其表述为已证明容器 OOM，不发布残留 findings。

#### Scenario: 启动与导入失败
- **WHEN** 进程未启动，或成功退出后结果缺失、超限、非法或导入失败
- **THEN** SHALL 分别保存 KB_SCAN_START_FAILED、KB_SCAN_RESULT_MISSING、KB_SCAN_RESULT_TOO_LARGE、KB_SCAN_RESULT_INVALID 或 KB_SCAN_RESULT_IMPORT_FAILED，未创建 tool run 时保留 attempt 级诊断。

#### Scenario: 超时证据不得由退出码代替
- **WHEN** 后端计时器到期终止进程，或进程自行退出 124/137
- **THEN** 前者 SHALL 为 KB_SCAN_TIMEOUT 并保存 timedOut=true 及真实已观察退出码或 null；后者 MUST NOT 仅按数值认定超时或 OOM。

### Requirement: KB 诊断采集必须独立有界并先脱敏再持久化
后端 SHALL 持续排空 stdout/stderr，每路保留脱敏后至多 256 KiB；机器记录单条不超过 16 KiB，每 attempt 至多 32 条且总量不超过 64 KiB，公开摘要不超过 8 KiB。SHALL 保存截断/读取失败事实，终止后排空不超过 10 秒；MUST NOT 无界 readAllBytes 或无限等待子进程管道。

#### Scenario: 洪泛及超长无换行
- **WHEN** stdout/stderr 同时洪泛且包含跨块凭据、超长行、UTF-8 或子进程持有管道
- **THEN** SHALL 在既定内存/时间内完成收集，保留截断说明；任何持久化介质及下载均不含凭据、源码正文、宿主绝对路径和原 SQL。

#### Scenario: 协议记录与旧工具
- **WHEN** stderr 含合法前缀 JSON、非法/超大/未知版本记录、错误 attempt 或无协议旧工具输出
- **THEN** SHALL 校验版本、身份和限额，拒绝不可信分类；旧工具以 UNAVAILABLE 或有限旧协议证据表达，不加载大型结果补诊断。

### Requirement: KB 确定性失败不得消耗重复执行次数
KB_SCAN 的内存分配失败、同预算超时、启动环境/输入/规则错误、无效输出以及未知工具非零退出 SHALL 不自动重试；仅明确瞬态基础设施失败或既有 worker 丢失恢复使用原有有界次数和退避。SHALL 分别记录分类 retryable、实际 retryScheduled、真实次数和决策原因，不新增嵌套重试，不改其他任务类型策略。

#### Scenario: 同输入失败只执行一次
- **WHEN** 内存失败或超时发生且现有 maxAttempts 大于一
- **THEN** SHALL 保存终态与 NON_RETRYABLE 决定，工具实际只执行一次；不自动调高资源、不启动后续自动报告链。

#### Scenario: 可恢复故障
- **WHEN** 已明确为瞬态基础设施错误，当前 attempt 仍有效且未耗尽次数
- **THEN** SHALL 按既有有界规则恢复固定输入，保存每次诊断；耗尽后终止，重复投递不再执行成功任务。

### Requirement: KB 诊断和结果发布必须受租约与事务保护
SHALL 按当前 attempt 围栏保存诊断及最终决策，旧 attempt 不得改写当前终态；取消与失租 SHALL 保持原语义。失败诊断不包含可供报告消费的半截结果；诊断存储失败不得掩盖原错误，成功结果已提交后不得因纯日志失败倒改状态。

#### Scenario: 取消或旧执行迟到
- **WHEN** 用户取消、worker 丢失或旧进程在新 attempt 领取后返回
- **THEN** SHALL 按取消/恢复流程处理，旧诊断只属于旧 attempt，不发布结果或安排旧 attempt 重试；不可获得的终止原因明确未知。

#### Scenario: 诊断存储失败
- **WHEN** 日志/附件写入失败而主数据库可用，或数据库整体不可用
- **THEN** 前者 SHALL 保留原始业务错误及诊断缺失标记；后者 SHALL 输出安全服务端摘要并由既有恢复记录丢失事实，不能伪造已落库证据。

### Requirement: KB 诊断必须通过既有权限接口可见
任务详情 diagnostics 与 KB 扫描 summary.failureDiagnostics SHALL 提供同一 attempt 的紧凑摘要；现有任务日志提供有界详情并可关联 attempt。项目/任务 SSE SHALL 在状态持久化后驱动刷新，只携带紧凑身份和状态；所有查询及下载 SHALL 沿用项目权限。

#### Scenario: 用户查看失败原因
- **WHEN** 有权限用户查看已失败任务、扫描详情或接收其终态事件后刷新
- **THEN** SHALL 看到一致的错误码、中文英文、真实次数及重试决定，不需读取完整 findings JSON 或登录服务器。

#### Scenario: 历史和权限
- **WHEN** 历史任务缺诊断，或其他用户访问任意诊断/日志/下载
- **THEN** SHALL 分别返回 null/UNAVAILABLE 且维持原查询能力，或按现有权限拒绝，不能泄露其他项目路径、计数和错误文本。

### Requirement: 失败诊断交付必须通过独立质量及规模验收
SHALL 在 Docker 执行后端完整单元测试与覆盖率，整体及受影响模块行/分支至少 90%，包含未加载自有代码，不降低门槛；SHALL 联合工具执行独立完整 Compose 及至少 1000 文件验收，记录实际命令、镜像、结果、覆盖率范围和报告。

#### Scenario: 规模失败与健康恢复
- **WHEN** 固定大样本发生可控内存失败、超时或输出洪泛
- **THEN** SHALL 验证诊断容量有界、错误可查询、确定性失败一次、无半截发布及下一正常任务可完成；真实资源限制触发与模拟异常分别记录，不宣称已解决外部 DPDK 性能。

#### Scenario: 验收环境和清理
- **WHEN** 运行全量测试、完整 Compose 构建及一次 up -d --wait
- **THEN** SHALL 使用独立容器/卷/网络/账户和资源上限，不修改用户或远程环境；测试失败/指标不足保留未完成任务，导出证据后清理专属临时资源。
