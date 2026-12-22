## ADDED Requirements

### Requirement: 资源失败必须区分预算、临时存储与证据恢复

Scanner SHALL 使用现有 `RVPORT_KB_DIAGNOSTIC ` 前缀和 `kb-diagnostic-v1` 协议，在既有条数及字节上限内保留真实阶段、可用的 attempt、配置与已应用限制、中英文安全原因和终态。新增事实仅允许兼容的白名单字段。

#### Scenario: 主动停止与真实分配失败
- **WHEN** 预算准入失败、真实 MemoryError、配置异常或系统限制不可应用
- **THEN** SHALL 分别说明事实，真实 MemoryError 保持 `pipeline.memory-budget-exceeded` 和实际异常类型，主动停止不得伪造 MemoryError 或容器 OOM，设置失败不能宣称系统限制已生效

#### Scenario: 临时存储不可用
- **WHEN** 创建失败、空间不足、事务写入失败、冷记录损坏或引用无法恢复
- **THEN** SHALL 区分可证实的失败原因并非零退出，禁止输出源码、密钥、宿主绝对路径、原始数据库异常或全量对象，不降级为成功报告

#### Scenario: 强杀及清理异常
- **WHEN** 进程被外部强杀或正式输出提交后临时清理失败
- **THEN** SHALL 区分外部观测和进程内事实，不补造死亡原因；提交后清理失败仅记录安全警告并保留待回收标记，不损坏已发布结果

### Requirement: 资源测量不得污染正式输出

独立测量入口 SHALL 保留预算、水位、阶段耗时、RSS、VSZ、文件与证据计数、缓存占用、淘汰与重载、批次及临时磁盘峰值，不改正式文件或稳定身份。

#### Scenario: 不可用指标或中断
- **WHEN** 某指标不可读或任务在阶段内中断
- **THEN** SHALL 标记不可用项和最后可信阶段，不能以零值、旧文件或调试进程的峰值冒充正式验收

### Requirement: 局部增强失败与资源故障分流
Scanner SHALL 记录受限且不含敏感参数的失败原因和降级范围。

#### Scenario: 增强不完整或发生内存和存储故障
- **WHEN** 增强不完整或发生内存和存储故障
- **THEN** SHALL 增强缺失时保留基线并说明原因，资源故障按既有失败协议处理，禁止吞掉 MemoryError。
