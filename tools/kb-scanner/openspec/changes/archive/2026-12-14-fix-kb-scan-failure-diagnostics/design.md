## Context

当前 CLI 在 `create_default_application().run()` 返回后只返回 exit_code，即使诊断已存在也不输出；正常报告投影前失败无法生成 scan-result.json。外层 orchestrator 虽捕获 MemoryError，内层 frontend 的通用异常分支仍可能先将其变成初始化错误。

本地 vectorscan 的独立复现观察到第 748 个文件附近 MemoryError/exit=2，这是资源失败证据，不是该文件语法错误证据；尚未复现外部 DPDK 输入。工具 config 中 schema v1 的历史描述以当前 CLI 默认 v2、显式 v1 实际兼容行为为准，不借本 change 重写报告模型。

## Goals / Non-Goals

**Goals:** 成功输出语义不变，失败时返回可供后端分类的真实、限长、安全诊断；预算未应用、分配失败和普通解析失败可区分。

**Non-Goals:** 不改变检测算法、条件宏/分支证明、排除路径匹配、语言范围、内存上限、性能结构或知识集。没有证据仍为 unknown，不承诺 RISC-V 编译或运行成功，不扩展 OS/驱动迁移职责。不实施后端任务重试/API。

## Decisions

### 1. 一个失败诊断协议，维持原主结果

协议依据仓库根 `backend/openspec/changes/archive/2026-12-14-fix-kb-scan-failure-diagnostics/contracts.md`，本工具规格同时冻结必要字段和限额，归档时两个根各同步自身规格及文档引用。CLI 输出 `RVPORT_KB_DIAGNOSTIC ` 前缀单行 JSON `kb-diagnostic-v1` 到 stderr；不增加第二份主结果，也不为了诊断生成半截 findings。保留现有退出码语义和成功 JSON/HTML/scan.log，新增诊断字段只能可选。

工具只输出安全的异常类别、实际阶段、中英模板、预算应用事实、可得的进度/最后位置和耗时。后端传入 `KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID` 时回显合法 UUID；独立调用允许缺省。禁止扫描过程根据这个值改变检测结论，后端负责真实 attempt 校验。

### 2. 异常保真和安全退化

逐个审计 CLI/流水线/实际 frontend 边界的宽泛 except，MemoryError 在普通 Exception 之前重新抛出或转换为带明确异常类型的统一 FATAL；不能依赖字符串包含 MemoryError。由运行上下文保留当前阶段、最后位置，内层有确切信息时先写固定小记录，避免外层只能写 orchestrator 丢失阶段。规则加载、context 建立、投影和输出写入都覆盖，不只 C/C++ 解析入口。普通依赖缺失/解析异常仍维持其原类别。

沿用 `pipeline.memory-budget-exceeded` 作为兼容码，但说明为“内存分配失败”，不能把每次 MemoryError 等同 RLIMIT_AS 达到上限。记录 configuredLimitMib、effectiveAddressSpaceLimitBytes 和 applied；显式 0、父限制更小、setrlimit 不支持/失败与配置非法分别保真，不因诊断再调整限额。RSS 仅实测可得才提供，并注明单位，不能用 configuredLimitMib 代替实际占用。

诊断编码器在进入重型分析前预建最小内存失败字节串；常规路径用白名单 DTO，不序列化整个 PipelineResult/分析图，不 format 全 traceback。若编码/写入过程再发生 MemoryError，最多一次尝试小型回退记录，不无限重试、不清除原退出状态。进程被 SIGKILL、系统完全耗尽或 stderr 不可写时允许没有记录，后端按外围证据降级。本设计不保证杀死后的日志必然存在。

### 3. 安全、有界且低开销

单行 16 KiB，单执行最多 32 条、累计 64 KiB，为终态 fatal 预留一条/字节预算；超限合并计数并标记 truncated。源文件路径仅项目相对且限长，不输出源码正文、环境变量、命令行、URL 凭据、异常 repr 或任意 details。message/message_en 来自稳定模板；不可安全提取的信息省略。UTF-8 截断保持可解析，超长字段和换行转义不能突破上限。

沿用已有进度信息做有界快照，不为了 totalFiles 再扫描完整目录。不逐文件发事件；只在已存在阶段切换、重要警告和终态输出，至少保留最后阶段。正式成功 artifacts、Clang/GCC 生成 x86 数据集、knowledgeRef 和检测结论保持原字节/语义约束。

### 4. 单元与集成职责

| 自有模块 | 独立单测及边界替身 |
|---|---|
| CLI/预算应用 | 假 application、resource/OS、stderr；成功、所有失败阶段、0/父限制/应用失败、坏配置 |
| frontend/流水线异常 | 假 parser/stage/knowledge/projector；MemoryError 不变成初始化错误，普通异常仍准确，最后阶段与位置不是根因 |
| 编码/脱敏/输出器 | 假时钟/写入器；字段白名单、双语、跨字段敏感值、无源码、16 KiB/32 条/64 KiB、fatal 预留、编码和写入再次失败 |

新增业务模块必须登记独立 unit-suite 映射。Docker 内执行独立 kb-scanner-test 全量单元门禁与各受影响模块测试，整体和模块行/分支至少 90%，包含未加载自有代码，不修改分母掩盖缺口；component/CLI/Compose 不替代单元测试。

真实 CLI 分别执行正常输入、受控分配失败、规则/输入非法和不可写输出；在隔离子容器施加真实 RLIMIT_AS 验证独立于异常注入的行为。至少 1000 文件固定输入只比较诊断体积、诊断开销、失败发布边界和不变的成功结果，不把本 change 当作扫描内存性能优化。

联合后端从根目录完成独立 Compose 全量构建和一次 up -d --wait，验证工具到任务详情/日志/SSE 的错误码、中文英文、attempt、不可重试及权限。联合验收证据可两边引用，但各自的工具/后端覆盖率不能互相替代。验收后删除专属测试容器、网络、卷及不再使用镜像，不调整用户环境。

## Risks / Trade-offs

- stderr 混合普通输出 → 固定前缀、版本、结构及 byte 限额；无协议旧版本由后端明确降级。
- MemoryError 的来源可能是系统或父限额 → 记录异常和已知限制，不声称容器 OOM 或准确根因。
- 异常处理范围易扩大 → 只改吞噬异常类型的诊断边界，成功检测结果必须回归一致。

## Migration Plan

先冻结协议夹具，再实现工具生产与后端消费；单独工具升级仍兼容旧后端，旧后端不理解 stderr 协议不代表已端到端修复。无数据迁移、无历史制品改写。归档前分别验证两根的任务与共同联调证据。

## Open Questions

无阻塞项。无法捕获的强杀保留明确证据缺口，后续性能优化依据本轮产出的真实诊断另行规划。
