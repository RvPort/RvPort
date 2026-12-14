## MODIFIED Requirements

### Requirement: KB 资源失败必须可诊断且不得发布半截结果
后端 SHALL 复用既有内存限额，通过独立有界协议优先接收失败诊断，并保存真实 attempt、reasonCode、toolDiagnosticCode、exitCode、phase、工具阶段、实际预算应用状态与双语说明；MUST NOT 依赖完整结果 JSON 存在，MUST NOT 将失败进程残留输出作为成功或合法 PARTIAL。

#### Scenario: 内存预算明确超限
- **WHEN** 子进程非零退出且有当前 attempt 合法 pipeline.memory-budget-exceeded 或结构化 MemoryError 诊断
- **THEN** SHALL 记录稳定内存失败原因与已知预算事实并保持 FAILED，不导入残留 findings；有其他或旧的有效产出时可按其独立身份供报告使用。
- **AND** SHALL 区分内存分配失败、地址空间限制和容器 OOM；证据不足时不声称预算数值等于峰值占用。

#### Scenario: 无完整诊断
- **WHEN** 进程被杀、超时或输出截断且不能证明内存超限
- **THEN** SHALL 只保存已证实退出/计时器超时/worker 丢失事实及诊断缺失原因，不从退出码 137 猜测 OOM，不以伪造证据不足代替技术失败。

#### Scenario: 配置与并发预算
- **WHEN** 使用默认 2048 MiB、显式 0 或配置的扫描预算启动任务
- **THEN** SHALL 记录配置与实际应用状态并保留 0 仅关闭子进程限额的含义，结合 worker 现有并发、JVM 与容器预算限流验证，不自动增大或关闭预算重试。

#### Scenario: worker丢失后的恢复
- **WHEN** 独立本地故障注入终止 worker 后租约过期
- **THEN** SHALL 按既有有界重试/终态策略恢复固定计划，隔离未发布输出并拒绝旧租约提交；正常子进程超限另验 worker 继续服务，不承诺所有容器 OOM 均可避免。

### Requirement: 扫描子进程 SHALL 受内存预算约束
`RvPortProperties.KbScan` SHALL 定义 `memoryLimitMib`（缺省 2048；0 表示不设限）。`KbScanRuntimeService` SHALL 将 `KB_SCANNER_MEMORY_LIMIT_MIB` 注入扫描器子进程环境；扫描器据此尝试设置自身 RLIMIT_AS，并记录是否应用及有效值。捕获的 MemoryError SHALL 转换为 `pipeline.memory-budget-exceeded` FATAL 诊断且可独立于报告输出；SHALL 保留 docker-compose worker 的既有内存限制，但 MUST NOT 保证任意容器 OOM 不影响 worker。

#### Scenario: 默认限额生效
- **WHEN** 未配置 memoryLimitMib 且 worker 执行 KB_SCAN
- **THEN** 子进程环境 SHALL 含 KB_SCANNER_MEMORY_LIMIT_MIB=2048，并记录工具实际应用结果。

#### Scenario: 显式关闭
- **WHEN** 配置 memoryLimitMib=0
- **THEN** 后端 SHALL 注入 0，扫描器不设置新的地址空间限额，不阻断扫描；既有父进程或容器限制不因此消失。

#### Scenario: 超限快速失败
- **WHEN** 扫描器分配失败并能捕获 MemoryError
- **THEN** 任务 SHALL 以 FATAL 诊断失败并保留 pipeline.memory-budget-exceeded 错误码，无效结果不发布且同输入不自动重试。
- **AND** SHALL 在独立受控资源测试中验证 worker 能继续处理正常任务；强杀无法产生工具诊断时记录证据缺失，不能虚构同样的 MemoryError。
