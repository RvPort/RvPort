## Context

StagedPipelineRunner 已调用 observe，C++ 遍历也记录文件位置。当前观测只服务于失败诊断。内部索引的临时表随实现变化，不能成为 Worker 的阶段信号。受控调用需要稳定信号，离线调用需要保持原有输出。

## Goals / Non-Goals

目标是暴露阶段边界、可信计数和临时目录归属。固定现有输入身份、Clang/GCC 生成知识集、架构分支判断和未知证据语义。缺失证据仍是未知，不据此判断 RISC-V 已就绪。不改缓存、图算法、SQLite 模式、超时策略或结果字段。

## Decisions

### 两端共用的传输约定

Worker 在子进程环境显式设置 `KB_SCANNER_PROGRESS_VERSION=1`，复用 `KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID` 的 UUID。CLI 在 stderr 输出 `RVPORT_KB_PROGRESS ` 加紧凑 UTF-8 JSON，每行一条，含前缀和换行最多 2,048 字节。以下为协议示例。

```text
RVPORT_KB_PROGRESS {"schemaVersion":"kb-progress-v1","attemptId":"00000000-0000-4000-8000-000000000001","seq":7,"kind":"pulse","stage":"frontend","elapsedMs":62000,"stageElapsedMs":60000,"unit":"files","processed":38,"total":200,"rssBytes":217055232}
```

- 必填字段截至 stageElapsedMs。seq 从 1 递增，可跳号。kind 取 start、pulse、finish，finish 仅表示该步骤成功结束。elapsedMs 与 stageElapsedMs 取进程和当前步骤的单调时钟差。可选 substage 见后文。时间及计数均为非负 64 位整数，缺失字段省略。
- unit 取 files、records、entities、relations、queries、findings、bytes。processed 表示本步骤该单位已完成量，total 仅在同一范围已知时给出且不得小于 processed。rssBytes 是 Scanner 当前 RSS。不可得时不填。进度记录不得带路径、源码、自由文本、凭据、命令或最终进度值。
- stage 顺序为 workspace、knowledge、frontend、normalizer、analyzer、detector、classifier、assessor、projector、output。analyzer 的 substage 依次为 evidence_graph、build_selection、test_assets、test_content、test_selection、architecture_family、function_multiversion、candidate_usage。evidence_graph 内按实际执行再细分为 entity_index、relations、proof_paths，使用这三个值替代该粗粒度 substage。空输入、短路与跳过均不虚构完成事件。其他阶段不传 substage。
- 切换时即时发送。长步骤每 30 秒合并一次最新观测，单次扫描只保留当前状态。Worker 独立计时，即使原生调用长时间无法回调也能说明最后观测距今多久。传输允许丢失，退出、超时、取消、发布和重试均由既有生命周期判定。
- Worker 另行注入 `KB_SCANNER_SCRATCH_PARENT`，指向 Worker 创建并持有的本次独占绝对目录。工具在其下继续使用 kb-scanner-UID/run-*，沿用 .owner 标记和排他锁。进度事件不传清理路径。

### 复用实际执行路径

在 cli、pipeline/orchestrator、pipeline/composite 及 evidence_graph 中沿已有调用边界挂接阶段计时，嵌套步骤切换时避免重复 start 和回退。区分 projector 与实际序列化发布，自定义实现若合并两步，仅报告已进入的边界。按相同工作单元批次结束后更新计数，不能将当前文件下标、全树枚举数或 SQLite 累计序号用作已完成量。缺少可靠分母时只报阶段与耗时。无额外文件遍历、图遍历或数据库全表计数。

失败诊断与进度共用 stderr 的分行发送边界，独立限流。整行发送、短写与断管有界处理，不在业务线程等待慢消费者，不改变全局 stderr 的阻塞模式。进度拥塞时合并 pulse，优先切换事件和 fatal，不挤占原 32 条、64 KiB 诊断预算。无效启用配置关闭进度。由 Worker 用阶段码生成双语页面文案，机器记录不写入 scan-result.json、HTML 或 scan.log。

### 临时目录归属

沿用 scratch(parent=...) 和 local_runtime。只在托管模式接受通过验证的私有父目录，校验目录类型、真实归属、权限、无链接并与输入、规则、输出互不包含。显式提供的无效路径必须拒绝并给出安全双语诊断，不回退到共享目录。Worker 持有外层执行锁，Scanner 运行期间持有内层 .owner 锁，正常及 SIGTERM 通过 finally 关闭 SQLite、恢复环境并删除本次目录。强杀后的外层回收交给 Worker。独立 CLI 保留原有过期 24 小时且可独占锁的回收规则，不提前清理其他运行。

### 验证及模块映射

| 自有模块 | 隔离单测边界 |
|---|---|
| CLI、观测器及编码 | 替身环境、时钟、RSS、stderr，覆盖禁用、乱序调用、洪泛、短写及 fatal 共存 |
| 编排、各语言计数、归一化、Analyzer、投影与输出 | 替身步骤、迭代器、发布器，断言实际进入顺序、单位、异常短路与零新增遍历 |
| scratch 和终止处理 | 替身文件系统、进程信号、锁、磁盘错误，验证归属和释放 |

维护独立测试映射。Docker 内运行 kb-scanner-test，整体和各受影响模块的行、分支分别至少 90%，包含未加载的自有源码。真实进程、协议对照和 Compose 联验另计。

## Risks / Trade-offs

- 单个原生调用可能跨越多个周期。Worker 使用“最近观测”及等待时长，不能宣称处理数量增加。
- SIGKILL 无法在工具内清理。即使首条进度尚未发送，Worker 也已掌握专属父目录。
- 扫描期间实时事件只用于展示，丢失或发送失败不得影响退出码、原始诊断或 V2/V3 结果。

## Migration Plan

先发布兼容旧调用的工具和脱敏夹具，再由后端启用。回滚时先关闭 Worker 的进度和托管目录注入，再回退工具。无数据库和历史制品迁移。
