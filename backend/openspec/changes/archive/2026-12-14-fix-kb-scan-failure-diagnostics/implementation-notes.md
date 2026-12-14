# 实施记录

## 范围

2026-12-14 在 `dev` 联合实施两个独立根下的同名变更。现有 `add-ai-migration-verification` 不属于本次范围。用户补充要求：内存优化可能涉及整体架构，留待后续；本次不提高内存或超时限额，不修改扫描算法、排除规则、结果分页、前端或用户部署。

## 安全边界细化

普通 stdout/stderr 无法可靠区分源码与无害日志，因此持续排空但仅保留字节计数、截断/缺失标记。独立解析有界机器记录，再将固定错误码、阶段、白名单异常类型、限制和真实执行身份投影为安全摘要。任意异常消息、SQL、URL、未知 JSON 字段不进入持久层；不使用原始首尾文本作兜底。这是设计中“安全白名单摘要”的具体实现。

首次真实数据库联调发现 SSE 日志级别 `WARNING` 不符合数据库 `WARN` 约束，已修正并更新单测。诊断附加写入改为任务围栏事务中的 NESTED 保存点，防止 PostgreSQL 语句失败后使整个终态事务失效；独立验收额外注入事件写入失败验证此边界。

## 测试映射与分母

| 模块 | 隔离单测 |
|---|---|
| KB 进程输出采集 | `KbDiagnosticOutputTests`：双流、超长行、JSON/版本/attempt、预算、管道异常 |
| KB 失败合同与分类 | `KbScanFailureTests`：退出/超时、MemoryError、错误阶段、双语、白名单 |
| KB 运行与原子发布 | `KbScanRuntimeServiceTests`、`KbScanRuntimeServiceUtilityTests` |
| 任务读取/存储 | `TaskServiceTests`、`TaskRepositoryTests`：权限、缺失、独立小查询、attempt 围栏 |
| 重试与终态 | `TaskWorkerServiceTests`、`TaskRetryPolicyTests`：真实调度、次数耗尽、取消、旧 attempt |

Java 执行默认 `mvn -B clean verify`，保留 JaCoCo 整体及包级门禁，纳入未加载的自有类；仅沿用项目已有的生成 jOOQ 等排除规则，不新增业务排除。后端资源 Python 沿用现有全量门禁。工具另行执行所有隔离 suite 和完整回归，不能用两端总和掩盖任意一端不足。

专属测试容器使用 2 CPU；后端 6 GiB、Maven 堆 1536 MiB，工具 5 GiB。日志和导出报告位于根目录 `.migration-reports/kb-diagnostics-20261214/`。测试未完成前不得将验收任务标记通过。
