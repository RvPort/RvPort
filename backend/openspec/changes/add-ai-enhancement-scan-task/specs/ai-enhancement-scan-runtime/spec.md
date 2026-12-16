## ADDED Requirements

### Requirement: 增强扫描任务的发起守卫

系统 SHALL 仅在项目存在 SUCCEEDED KB 扫描（当前源码修订）且无进行中的增强任务时允许发起 `AI_ENHANCE_SCAN`；并发 SHALL 单飞行互斥（hasActive 排除终态任务防幽灵锁）；失败任务重试 SHALL 复活 FAILED 运行。

#### Scenario: 正常发起

- **WHEN** 用户对有成功 KB 扫描的项目发起增强扫描
- **THEN** 创建 AI_ENHANCE_SCAN 任务并入队，运行记录 PENDING

#### Scenario: 并发互斥

- **WHEN** 已有进行中的增强任务时再次发起
- **THEN** 请求被拒绝并提示已有任务进行中

### Requirement: 执行器容器运行

增强扫描 SHALL 在 ai-executor 一次性容器内运行 riscv-enhance-scan 技能（经 AI_MIGRATION_SKILL_PATH 切换）：KB 扫描的 SCAN_RESULT_JSON 投影至 /app/input/scan-result.json（只读）、源码快照至 /app/input/source/（只读）、结果落 /app/output/scan-result-enhanced.json；实时日志流、取消登记、4GiB 隔离与 AI_MIGRATION_VERIFY 同链。

#### Scenario: 投影与执行

- **WHEN** 增强任务被 worker 认领
- **THEN** 投影产物与源码快照后启动执行器容器，技能按平台模式执行三段并输出增强文件

#### Scenario: 结论文件权威判读

- **WHEN** 容器退出
- **THEN** 以 /app/output/scan-result-enhanced.json 存在且通过技能校验器为成功判据，stdout 尾行 DONE/FAIL 为辅助信号

### Requirement: 回写桥接

系统 SHALL 将增强文件中每条 finding 的 enhance-review extensions 桥接为平台建议：not_needed→REMOVE、needs_migration→KEEP、uncertain→KEEP 附人工复核标记、scope_out 不落建议；extensions 的 evidence（quote/reading）映射为建议 reason 与 sourceRefs。技能新增的 finding SHALL 落为 INSERT 类型建议（附完整 v2 finding JSON），经人工确认后插入报告条目。

#### Scenario: verdict 翻译落库

- **WHEN** 增强任务成功且增强文件通过校验
- **THEN** 四类 verdict 按映射落建议表，重跑覆盖 PROPOSED 语义与既有链一致

#### Scenario: 新增 finding 人工确认

- **WHEN** 用户在工作台对 INSERT 建议点击确认
- **THEN** 该 v2 finding 作为新报告条目插入（origin 标注 AI_ENHANCE 来源），建议行转 ACCEPTED
