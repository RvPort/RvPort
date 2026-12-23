## Why

vectorscan 的一次 V3 扫描在 1,800 秒超时前已进入证据图后续分析，但外部只能看到“执行 KB Scanner”。现有 observe 只更新进程内诊断，强杀时还会遗留约 11.66 GiB 的 SQLite 主文件。用户需要知道实际执行到了哪里，调用方需要安全识别并回收本次临时空间。

## What Changes

- 为托管调用增加可选的阶段、子阶段和计数事件，覆盖文件解析、归一化、Analyzer 八步及证据图内部步骤、检测、分类、评估、投影和输出。调用方据此显示进度并生成双语日志。
- 支持 Worker 指定本次独占的临时父目录，保留现有所有权、标记、锁及独立 CLI 过期回收。区分正常退出、可处理终止和强杀。
- 保持 scan-result.json 的 V2/V3 协议、HTML、scan.log、失败诊断和退出语义。无进度消费者时维持既有调用行为。
- 性能工作继续由 implement-memory-bounded-scanner-pipeline 跟踪。本次不调整扫描算法、缓存、内存、并发、证据和报告大小，也不引入操作系统或内核迁移分析。

## Capabilities

### New Capabilities
- `kb-scanner-live-progress` 提供受控的进度事件与托管执行临时目录约定。

### Modified Capabilities
无。既有失败诊断预算和报告协议继续独立生效。

## Impact

仅涉及 KB Scanner 的 CLI、流水线、阶段观测点、临时目录管理、工具文档和测试。保留 Clang/GCC 生成的 x86 知识资产及来源。CLI 开关、编码、阶段计数、取消与清理分别配套隔离单测。与 backend 下同名变更联合验收，工具不计算平台百分比、不管理平台超时。
