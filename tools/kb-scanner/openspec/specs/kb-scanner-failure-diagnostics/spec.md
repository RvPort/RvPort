## Purpose

定义 KB Scanner CLI 的独立失败诊断协议、异常保真、有界安全输出及联合验收要求。确保流水线无法生成完整报告时仍可尽力输出真实阶段和资源限制事实，同时保持成功结果语义、不泄露源码或凭据，并明确强杀等不可观测场景的边界。

## Requirements

### Requirement: CLI 必须在没有完整报告时输出失败诊断
CLI SHALL 在 stderr 以 `RVPORT_KB_DIAGNOSTIC ` 前缀输出单行 JSON `kb-diagnostic-v1`，包含 code、severity、实际 stage、message、message_en、可得的安全异常类型和预算信息。注入合法 KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID 时 SHALL 回显，独立调用允许为空；诊断不成为第二份扫描主结果。

#### Scenario: 流水线失败短路
- **WHEN** workspace、knowledge、frontend、后续阶段或投影失败，scan-result.json 未生成
- **THEN** SHALL 尽力输出安全结构化失败记录并返回现有非零退出码，不制造成功 findings 或半截报告。

#### Scenario: 成功与报告兼容
- **WHEN** 执行同一正常样本的默认 v2 或显式 v1 输出
- **THEN** SHALL 保持原 JSON/HTML/scan.log、知识引用和检测结论；诊断扩展不改变规则、架构证明、排除语义和生成知识数据集。

### Requirement: MemoryError 必须保留真实异常类型
CLI、流水线及被使用的 frontend/适配器 SHALL 在通用 Exception 之前保留 MemoryError 的资源失败语义，输出 `pipeline.memory-budget-exceeded` FATAL 及 exceptionType=MemoryError，不转为解析器初始化/安装错误。SHALL 记录预算应用事实，不将地址空间预算或最后位置当作测量占用/根因。

#### Scenario: 解析阶段分配失败
- **WHEN** parser/前端依赖或下游自有代码抛出 MemoryError
- **THEN** SHALL 保留可得的实际 stage 和 lastObservedFile，以内存分配失败终止；最后文件不被标注为根因文件。

#### Scenario: 普通初始化失败
- **WHEN** parser 缺失或初始化抛出非 MemoryError 异常
- **THEN** SHALL 保留初始化失败类别，不能仅按异常字符串或相似文本推断为内存失败。

#### Scenario: 限制未应用或更严格父限制
- **WHEN** 配置 0、父 RLIMIT 更小、设置失败/不支持或预算配置非法
- **THEN** SHALL 分别记录真实配置与有效限制/应用状态，合法预算说明不改变扫描退出码，非法配置受控失败；不能为了诊断修改既有预算或假定容器无限内存。

### Requirement: 诊断编码必须低开销有界且不泄露输入
工具 SHALL 白名单序列化诊断，使用中英文安全模板；单记录至多 16 KiB、单执行至多 32 条且合计 64 KiB，为最终 fatal 预留容量。MUST NOT 序列化完整分析图/结果/traceback，输出源码正文、环境/凭据/绝对宿主路径，或为计数新增完整源码遍历。

#### Scenario: 大量诊断与超长字段
- **WHEN** 多阶段警告、超长相对路径、多字节文本及特殊字符超过容量
- **THEN** SHALL 在限额内产生可解析记录，标明 truncated 并保留终态摘要，内存使用不随 findings/文件数增长。

#### Scenario: 低内存再次失败
- **WHEN** 常规诊断编码/输出再次触发 MemoryError 或写入错误
- **THEN** SHALL 至多尝试一次预建最小安全记录，保留原非零退出状态，不无限递归、不以诊断失败覆盖原失败。

#### Scenario: 无输出机会
- **WHEN** 进程遭 SIGKILL 或 stderr 完全不可写
- **THEN** SHALL 不承诺产生完整诊断；调用方按实际终止事实处理，不伪造工具根因或已成功日志。

### Requirement: 诊断改动必须具备独立单元及联合验收
每个新增或修改的自有诊断/异常/CLI 模块 SHALL 登记隔离单元测试，假 parser、OS、时钟和写入器覆盖正常、边界、异常；Docker 中整体及受影响模块行/分支覆盖率 SHALL 至少 90%，包含未加载自有代码。真实 CLI、真实受限容器和 Compose 不得替代单测。

#### Scenario: 工具和后端联调
- **WHEN** 固定正常输入、至少 1000 文件输入、真实 RLIMIT_AS 分配失败、可控异常和信号终止分别运行
- **THEN** SHALL 分开记录证据，验证后端正确消费错误/预算/attempt/双语及无残缺发布；不得将未复现外部 DPDK 故障声明为已修复。

#### Scenario: 质量和资源边界
- **WHEN** 执行独立工具单测、两端完整 Compose 构建和一次 up -d --wait
- **THEN** SHALL 记录实际命令、结果、覆盖率范围与报告位置，未达标不标完成，验收后清理专属资源且不修改用户/远程环境。
