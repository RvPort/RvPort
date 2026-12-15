## 1. 管线接线

- [ ] 1.1 RvPortTaskTypes.AI_ENHANCE_SCAN + TaskMetadataResolver 三处 switch + TaskDomainFinalizationRepository.DOMAINS。
- [ ] 1.2 changeset 0147：ai_enhancement_scan_runs 运行表 + report_enhancement_suggestions.verdict 扩 'INSERT' + state 兼容；带库断言入 LiquibaseMigrationTests。
- [ ] 1.3 发起守卫：SUCCEEDED KB 扫描存在 + 当前源码修订一致；单飞行互斥（hasActive 排除终态）；重试复活语义（照 AI_MIGRATION_VERIFY）。

## 2. 投影与执行

- [ ] 2.1 投影器：KB 扫描 SCAN_RESULT_JSON artifact → /app/input/scan-result.json；源码快照 → /app/input/source/（照 AI_MIGRATION_VERIFY 的 synth-input 模式）。
- [ ] 2.2 运行时：ExecutorContainerService 一次性容器 + AI_MIGRATION_SKILL_PATH=riscv-enhance-scan + prompt（平台约束提示词）+ 4GiB 隔离 + 日志流 + 取消登记；stdout 尾行 DONE/FAIL 判读（结论文件 scan-result-enhanced.json 权威）。
- [ ] 2.3 失败映射：INPUT_MISSING/INPUT_INVALID/OUTPUT_LIMIT_EXCEEDED/INTERNAL_ERROR → 任务错误码与可重试性（照 PR #48 九项加固口径）。

## 3. 回写桥接

- [ ] 3.1 桥接器：enhance-review extensions → 建议表（not_needed→REMOVE / needs_migration→KEEP / uncertain→KEEP+复核标记 / scope_out 跳过；evidence→reason+sourceRefs）。
- [ ] 3.2 INSERT 建议类型：新 finding 全文落 adjustment jsonb；确认动作插入 report_review_items（origin=SCANNER 变体，附 diagnostics 关联）。
- [ ] 3.3 单测：桥接映射真值表（四 verdict×证据有无）、INSERT 确认落库、重跑覆盖语义。

## 4. 呈现与交互

- [ ] 4.1 KB 抽屉/报告面板增强任务入口（发起/进度/产物下载）。
- [ ] 4.2 工作台 INSERT 建议卡（查看新 finding 全文 → 确认插入 / 推翻）。

## 5. 门禁与验证

- [ ] 5.1 单测 + jacoco 90/90（容器 clean verify 口径）；前端 tsc -b + vitest。
- [ ] 5.2 端到端：compose 栈真实扫描产物 → 发起增强任务 → 执行器跑通 → 桥接落库 → 工作台处置 → 报告消费（本机可跑：执行器无 Landlock 依赖）。
- [ ] 5.3 openspec validate --strict 收尾。
