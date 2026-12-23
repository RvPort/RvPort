## Context

KbScanRuntimeService 当前仅在 5、15、75、95 写入进度。KbDiagnosticOutput 持续排空输出，但 Worker 在 waitFor 返回后才记录脱敏摘要。项目页面对 kb-scan 消费 task.progress，忽略 task.log，动态区仅保留最近 20 条。仅追加 stderr 或日志无法改善实时进度。

## Goals / Non-Goals

目标是让现有页面实时显示正在做什么、已完成多少、距执行上限还有多久，以及失败后的处理情况。保留 KB_SCAN 的权限、任务历史、租约、取消、重试、结果原子发布及 V2/V3 消费。不改前端、扫描算法、资源预算、其他任务类型或现有部署。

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

### 从事件生成页面进度

| 进度区间 | 实际工作 |
|---|---|
| 0–5 | 任务启动与输入检查 |
| 5–10 | 固定源码、文件清单与排除范围 |
| 10–15 | 有效输入、输出目录和进程准备 |
| 15–25 | Scanner 工作区、知识包与源码解析，分别从 15、16、17 开始 |
| 25–35 | 归一化 |
| 35–45 | 实体索引从 35 开始，关系构建从 40 开始 |
| 45–50 | 证明路径 |
| 50–60 | 构建选择、测试资产、测试内容、测试选择、架构家族、函数多版本、候选用途，起点依次为 50、52、53、54、55、56、58 |
| 60–65 | 检测、分类、风险评估，起点为 60、62、64 |
| 65–75 | 报告投影与文件输出，起点为 65、72 |
| 75–95 | 成功退出后校验制品、流式入库、登记及事务发布 |
| 95–100 | 已提交结果的收尾，由任务成功终态写入 100 |

区间是业务里程碑，不代表剩余时间。按同范围有效正分母向下取整插值，阶段内上限为下一里程碑减一，粗粒度 analyzer 或 evidence_graph 只报起点。重试显示真实 attempt，使用已持久进度作下限，当前阶段文字独立更新。无分母或总数为零只更新说明。跳过的步骤不补造计数。实际导入前最高 74，发布提交前最高 94。沿用现有 95 的提交后位置。失败、取消、失租不得补齐成功进度。

### 采集、持久化和联调

在 KbDiagnosticOutput 按前缀分流，校验 UTF-8、行长、严格字段白名单、版本、真实 attempt、枚举、范围、序号和阶段顺序。超长行排空至换行，错行只记有界丢弃计数。保留已有 kb-diagnostic-v1 配额和 fatal 优先级。管道读取线程不访问数据库，在内存中保留有限的阶段切换队列与单个最新 pulse。Worker 在同一个绝对截止时刻之前分段等待，阶段到达即唤醒。持久化与进程截止监督解耦，防止数据库慢写拖延强制终止。

通过 TaskExecutionContext 的租约保护通道更新 tasks 并追加 task.progress，支持已有 message 和 messageEn 字段，补齐普通进度事件双语写入链路。事务提交后发送 SSE，不改 stageId=kb-scan。每阶段起止、预警及终态写入有界双语任务日志，每 30 秒最多一条常规摘要。长时间无新信号时记录最近观测阶段、已用时和距上次信号的时间，不模拟进展。相同百分比允许说明变化，避免 pulse 触发全量详情读取。原始日志仍脱敏，允许通过日志接口回看完整阶段序列。

| 对接入口 | 约定 |
|---|---|
| GET /api/projects/{projectId}/task-events | 订阅 task.progress，按现有事件游标补发，task.log 仅提示日志变化 |
| GET /api/tasks/{taskId} | 刷新、断线或事件缺口时读取当前状态、百分比与最近说明，终态优先 |
| GET /api/tasks/{taskId}/logs | 依已有权限查询详细阶段摘要与警告，保留任务日志流及历史补发 |

示例为“关系构建中 · 已处理 83,000 条关系 · 用时 23 分钟 · RSS 535 MiB”和“Building relations · 83,000 processed · 23 min elapsed · RSS 535 MiB”。数量仅在可信时展示。没有新观测时改为“最近观测为关系构建，已 60 秒无新计数”。常用信息在首行 120 字内。新增联调文档及中英夹具，覆盖断线、旧工具、同百分比新消息、预警和失败。不得要求前端解析 stderr。

### 时限与回收

1. 沿用 RVPORT_KB_SCAN_TIMEOUT_SECONDS。任务创建时固化有效正整数秒数，执行优先读取 TaskView.timeoutSeconds，历史缺值回退 Worker 配置及 1,800 秒。API 与 Worker 的部署默认保持 1,800 秒。独立本地长任务配置示例两端同设 10,800 秒，仅对新任务生效。保留原参数校验，不将 0 解释为无限。无需修改根 Compose 默认值或用户 .env。
2. Scanner 启动后按单调时钟计算唯一截止点。剩余时间首次进入 min(60 秒, 总时限的 10%) 时发送一次双语预警，说明已用、上限、剩余及最近阶段，百分比不变。短时限按毫秒计算。完成或取消后不补发。无进度协议时仍有等待心跳和预警。
3. 截止时若进程仍存活即冻结超时事实，先发 TERM，最多等待 5 秒再强杀仍存活的本次进程树，保留既有最多 10 秒排空约束。取消、失租、线程中断也需释放资源，保留各自主因和租约围栏。超时使用 KB_SCAN_TIMEOUT、实际退出码或 null、实际时限和最后可信观测，缺失时标未知。同预算超时不重试，禁止半成品发布。日志或清理失败不能改写主因或已发布结果。
4. Worker 在受管私有根下按 attempt 和随机标识新建 0700 目录，保存可信归属标记及外层锁，输入、输出及用户目录均隔离。只在确认进程树退出、标记和目录身份一致且内层锁可独占后，使用不跟随链接的受限删除。正常、异常、取消及强杀均在 finally 触发。无法证明归属、仍锁定或清理失败时告警并保留。Worker 启动和周期巡检仅回收本机制创建、已失去有效租约且无存活占用的残留，限制每批数量和耗时。禁止根据 stderr 或任务输入删除路径，不接管旧共享根。旧 Scanner 忽略新变量时仅清理自己的空父目录。

## Risks / Trade-offs

- 异步写入可能晚于任务结束。按 task、attempt 和 seq 丢弃过时记录，关闭消费后再进入导入或失败处理。数据库不可用时沿用框架恢复，不能吞掉取消或失租。
- 运行日志数量增加。限制单条字节、频率及待写队列，保留关键阶段，避免逐文件 SSE。具体数字和响应字段通过联调夹具验证。
- 阶段计数有间断。首次发布不依赖预估总时长，不把扫描器内部表名作为接口。

## Migration Plan

先用工具端夹具验收，再部署 Worker。回滚关闭两个新变量，旧任务、结果和日志仍可读。模块按事件解析、进度映射、持久化与双语、时限监督、进程树及临时目录回收分别隔离测试，使用假时钟、假进程、管道、仓库、文件及锁替身。Docker 内整体和各受影响模块行、分支均至少 90%，包括未被加载的自有源码。独立 Compose 验收成功、超时、取消、失租和恢复。
