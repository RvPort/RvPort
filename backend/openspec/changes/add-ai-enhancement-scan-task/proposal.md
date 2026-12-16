## Why

增强扫描已落地为 REPORT_AI_REVIEW 复核会话的叠加层（add-ai-enhancement-scan），但其执行依赖 worker 内 review 沙箱的 Landlock（内核 ≥5.13 且启用），当前验证主机均不具备——AI_ENHANCED 真机端到端被阻塞。技能侧 riscv-enhance-scan 已交付并在执行器容器调试跑通（平台模式：零 Subagent 顺序亲为、校验器终检、DONE/FAIL 出口），执行器隔离靠容器边界、不依赖内核特性。应将增强扫描切换为执行器独立任务，同时保留并复用既有建议落库/人工处置/呈现链路。

## What Changes

- 新任务类型 `AI_ENHANCE_SCAN`：接入标准任务管线（枚举/元数据/域收敛/孤儿容器回收），复用 ExecutorContainerService 一次性容器链（与 AI_MIGRATION / AI_MIGRATION_VERIFY 共用 ai-executor 镜像与容器服务，技能经 AI_MIGRATION_SKILL_PATH 切至 riscv-enhance-scan）。
- 输入投影：KB 扫描的 SCAN_RESULT_JSON artifact → `/app/input/scan-result.json`；源码快照 → `/app/input/source/`（只读）。
- 结果回写桥接（技能 scan-result-enhanced.json → 平台建议表）：
  - `not_needed` → REMOVE 建议（reason/reason_en/证据引用随行）；`needs_migration` → KEEP；`uncertain` → KEEP + 需人工复核标记（不自动剔除）；`scope_out` 不进建议表。
  - 新增 finding → 建议表新类型 INSERT（附完整 v2 finding JSON），人工在工作台确认后插入 report_review_items。
  - extensions.enhance-review 的 evidence（quote/reading）映射为建议的 reason/reason_en 与 sourceRefs。
- 人工处置复用既有 ACCEPT/OVERTURN 动作与工作台 UI；INSERT 确认走新增动作。
- 发起守卫：项目有 SUCCEEDED KB 扫描 + 当前源码修订；并发单飞行互斥；重试复活。
- AI_ENHANCED 报告模式保留（Landlock 可用主机仍可走复核叠加），两者共用建议表与工作台。

## Capabilities

### New Capabilities

- `ai-enhancement-scan-runtime`：独立增强扫描任务的投影、执行器运行、回写桥接、发起守卫合同。

### Modified Capabilities

- `report-enhancement-suggestions`：建议来源扩展（复核会话 / 独立执行器任务），INSERT 类型与确认动作。

## Impact

- backend：RvPortTaskTypes/TaskMetadataResolver/TaskDomainFinalizationRepository、新 `ai/enhancement/` 包（投影器+运行时+handler+桥接器）、changeset 0147（建议表 verdict 扩 INSERT + state）、报告生成消费点兼容。
- frontend：KB 阶段抽屉增强入口、建议表 INSERT 卡。
- 技能仓库（独立 PR）：riscv-enhance-scan 平台模式已就绪（feat 分支），合入 master 后经 SKILLS_REVISION 重建镜像。
- 不改动：AI_MIGRATION/AI_MIGRATION_VERIFY 既有链路、worker 内复核沙箱、报告渲染合同。
