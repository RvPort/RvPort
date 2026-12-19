--liquibase formatted sql

--changeset rvport:0150-optimize-repair-kind
-- OPTIMIZE_REPAIR：性能优化发布——task 溯源 optimize 任务，发布由任务收尾自动执行（无 attempt 包围，
-- 与 VERIFY_REPAIR 同真值表）。0145 同构：kind 约束、表级匿名 CHECK、origin 约束三处并集扩展。
ALTER TABLE source_repair_sessions DROP CONSTRAINT source_repair_sessions_kind_check;
ALTER TABLE source_repair_sessions ADD CONSTRAINT source_repair_sessions_kind_check
    CHECK(kind IN ('MANUAL_REPAIR','AI_REPAIR','AI_REVERT','IMPORT','VERIFY_REPAIR','OPTIMIZE_REPAIR'));
-- 真值表（0145 同构）：OPTIMIZE_REPAIR=task 非空+attempt 空；其余 kind 同空性保持一致。
ALTER TABLE source_repair_sessions DROP CONSTRAINT source_repair_sessions_task_attempt_check;
ALTER TABLE source_repair_sessions ADD CONSTRAINT source_repair_sessions_task_attempt_check
    CHECK((kind IN ('VERIFY_REPAIR','OPTIMIZE_REPAIR') AND task_id IS NOT NULL AND attempt_id IS NULL)
        OR (kind NOT IN ('VERIFY_REPAIR','OPTIMIZE_REPAIR') AND (task_id IS NULL)=(attempt_id IS NULL)));
ALTER TABLE source_repair_sessions DROP CONSTRAINT source_repair_sessions_task_required_check;
ALTER TABLE source_repair_sessions ADD CONSTRAINT source_repair_sessions_task_required_check
    CHECK(kind NOT IN ('AI_REPAIR','VERIFY_REPAIR','OPTIMIZE_REPAIR') OR task_id IS NOT NULL);
ALTER TABLE source_commit_records DROP CONSTRAINT source_commit_records_origin_check;
ALTER TABLE source_commit_records ADD CONSTRAINT source_commit_records_origin_check
    CHECK(origin IN ('IMPORT','AI_REPAIR','AI_REVERT','MANUAL_REPAIR','VERIFY_REPAIR','OPTIMIZE_REPAIR'));
