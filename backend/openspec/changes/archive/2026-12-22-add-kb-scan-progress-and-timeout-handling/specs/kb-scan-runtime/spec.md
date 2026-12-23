## MODIFIED Requirements

### Requirement: KB 扫描必须写入进度、日志和 tool run
KB_SCAN handler SHALL 通过任务执行上下文写入阶段进度、日志事件和工具执行记录。当前 attempt 的阶段切换及长步骤 SHALL 通过现有项目 SSE 和持久化任务状态展示。

#### Scenario: 写入阶段进度
- **WHEN** KB_SCAN handler 校验输入、准备输出、启动 scanner、解析结果和导入 findings
- **THEN** handler SHALL 写入单调不减的任务进度事件，允许同百分比更新有意义的说明
- **AND** 项目级 SSE SHALL 在事务提交后推送 stageId 为 kb-scan 的 task.progress，提供 message 和 messageEn

#### Scenario: 写入任务日志
- **WHEN** Scanner 产生 stdout、stderr 或 scan.log
- **THEN** 后端 SHALL 写入任务日志和任务级日志事件
- **AND** 日志内容 SHALL 经过脱敏和大小控制
- **AND** 任务级日志 SSE SHALL 能补发历史日志并推送新增日志

#### Scenario: 写入 tool run
- **WHEN** 后端调用 KB Scanner
- **THEN** 后端 SHALL 写入 `tool_runs`
- **AND** `tool_runs.tool_name` SHALL 使用稳定工具名 `kb-scanner`
- **AND** `tool_runs.exit_code` SHALL 保存进程退出码，无法观察时按既有诊断契约为空
- **AND** `tool_runs.summary` SHALL 保存版本、规则集摘要、输出摘要、耗时和安全诊断摘要

#### Scenario: 大项目运行和重连
- **WHEN** Scanner 运行跨越多个阶段，用户刷新、断线重连或最近记录超过 20 条
- **THEN** SHALL 按设计所列里程碑及同范围已完成量推进，任务详情可恢复最近状态，项目事件可按现有游标补发，任务日志可查更早阶段，三者保持原权限隔离
- **AND** 进程成功退出前最高 74%，结果提交前最高 94%，提交后可到 95%，仅任务成功终态达到 100%

#### Scenario: 长时间无回调或旧工具
- **WHEN** 30 秒内没有有效更新，或仅有旧版诊断
- **THEN** 进程仍运行时 SHALL 每 30 秒提供有界等待说明，区分最近阶段、观测间隔、已用时间、执行上限及可得计数和 RSS，未知值省略，禁止按耗时推算进度或捏造工具阶段

## ADDED Requirements

### Requirement: 进度事件必须有界且受执行身份约束
Worker SHALL 从 stderr 独立解析 kb-progress-v1，遵循 2,048 字节行限、白名单和当前 attempt 围栏。SHALL 将排空、截止监督与持久化隔离，保持 kb-diagnostic-v1 预算、日志脱敏和终态一致性。

#### Scenario: 伪造、迟到和洪泛
- **WHEN** 收到非法版本、错 attempt、未知字段、负数、超长行、重复序号、回退步骤、洪泛或终态后的消息
- **THEN** SHALL 丢弃非法或迟到记录，限制待处理数量，允许合并普通更新，不增加失败诊断消耗，不写出原始内容，不阻塞排空或延后截止

#### Scenario: 重试和日志故障
- **WHEN** 合法重试从头运行、租约丢失、进度写入失败或成功发布后辅助日志失败
- **THEN** SHALL 区分实际尝试，旧执行不可覆盖当前结果，保留取消与失租行为，辅助失败不改变已提交结果或原始错误

### Requirement: 扫描时限、预警与终止应使用相同预算
后端 SHALL 固定每个任务的有效正数秒预算，从 Scanner 启动按单调时钟计时。预警、心跳、终止和诊断使用同一预算，不得因消息到达重置时限。

#### Scenario: 配置与历史任务
- **WHEN** API 固化了 10,800 秒而 Worker 配置不同，或历史任务未记录有效值
- **THEN** 前者 SHALL 使用 10,800 秒，后者使用有效 Worker 配置并在未配置时回退 1,800 秒，当前部署默认及其他任务不变

#### Scenario: 临近上限与真实超时
- **WHEN** 运行中剩余预算进入最后 60 秒或最后 10% 中较短的窗口
- **THEN** 每 attempt SHALL 只发一次双语进度预警和相应日志，标明已用、总预算、剩余与最近观测，预警本身不推进百分比
- **AND** 截止仍未退出时 SHALL 记录 KB_SCAN_TIMEOUT、真实耗时和可得的最后阶段，先请求终止，最多 5 秒后强杀仍存活的本次进程树，保留最多 10 秒排空限制，不发布结果，不按相同预算自动重试

#### Scenario: 终态竞争
- **WHEN** 进程提前退出、取消、失租或截止前已进入导入
- **THEN** SHALL 停止 Scanner 预警和心跳，遵守实际终态与租约，禁止把清理阶段的信号、退出码或导入耗时误判为 Scanner 超时

### Requirement: 强杀后应主动回收受管临时空间
Worker SHALL 在启动前准备私有执行目录并记录可信归属。仅对自己管理、身份一致、无活跃占用的目录执行受限回收，不依赖收到进度消息。

#### Scenario: 成功、失败、取消或强杀
- **WHEN** 本次进程树确认退出且所有权、标记、目录身份和锁均满足要求
- **THEN** SHALL 在本次收尾主动清理临时数据库、日志文件及临时父目录，保留正式任务日志、源码、结果及其他运行目录

#### Scenario: Worker 重启或证据不足
- **WHEN** Worker 意外退出、目录被替换、存在链接或持锁进程、回收出错
- **THEN** SHALL 在启动及后续巡检有界复查受管残留，只回收已确认失活且无有效租约的目录，证据不足时保留并安全告警，禁止扫描删除旧共享根或覆盖原始任务结论
