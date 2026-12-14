# 验收计划与执行入口

实施及验收已完成，实际资源名称、命令与结果以 [实施验收记录](verification.md) 为准。以下保留提案时的验收方案，示例名称不替代实际执行证据。

本工具的独立单元映射、规模门禁及资源边界见 [设计](design.md) 和 [24 项任务](tasks.md)。完整双根执行命令与联合验收矩阵见 [后端联合验收计划](../../../../../../backend/openspec/changes/archive/2026-12-14-fix-kb-scan-exclusion-scope/verification-plan.md)。两个根各自执行覆盖率及 OpenSpec 校验，不能只引用另一根通过。

工具先完成策略、发现和范围协议验证，再允许后端接入。整体及所有受影响模块行/分支至少 90%，真实 CLI/组件/Compose 不替代隔离单元。共享 [规则向量](contract-vectors.json) 与后端副本须保持相同内容 hash。

提案阶段未运行单元/覆盖率/Compose，不将探索期的小夹具当作本次实现验收。工具验收报告保存在本工具 .migration-reports/kb-exclusion/，实施完成后填写本 change 的 verification.md，导出后清理专属临时资源。
