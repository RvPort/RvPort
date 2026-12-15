--liquibase formatted sql

--changeset rvport:0149-ai-migration-optimize-runs
-- 性能优化第三步（riscv-optimize 技能执行器链）：运行表 + 任务类型/产物 owner 约束扩展。
-- 说明：本 changeset 基于不含 AI_ENHANCE_SCAN（增强扫描独立分支 0146-0148）的谱系编写；
-- 含增强扫描的实例（其 tasks_type_chk/owner_type_chk 已含 AI_ENHANCE_SCAN）需按其现状
-- 手工扩展或合并本 changeset 后调整约束内容。
CREATE TABLE IF NOT EXISTS ai_migration_optimize_runs (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id uuid NOT NULL REFERENCES projects(id),
    task_id uuid UNIQUE REFERENCES tasks(id),
    migration_run_id uuid NOT NULL REFERENCES ai_migration_runs(id),
    verify_run_id uuid REFERENCES ai_migration_verify_runs(id),
    status text NOT NULL,
    summary jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    started_at timestamptz,
    finished_at timestamptz,
    CONSTRAINT ai_migration_optimize_runs_status_chk CHECK (status IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMEOUT'))
);

CREATE INDEX IF NOT EXISTS ai_migration_optimize_runs_migration_run_idx ON ai_migration_optimize_runs (migration_run_id, created_at DESC);
CREATE INDEX IF NOT EXISTS ai_migration_optimize_runs_project_created_idx ON ai_migration_optimize_runs (project_id, created_at DESC);

ALTER TABLE tasks DROP CONSTRAINT IF EXISTS tasks_type_chk;
ALTER TABLE tasks ADD CONSTRAINT tasks_type_chk CHECK(type IN (
    'SOURCE_GIT_SYNC','SOURCE_DEPLOY','ENV_TEST_CONNECTION','ENV_COLLECT','ENV_RUN_SCRIPT',
    'DEPENDENCY_ANALYSIS','DEPENDENCY_AUTO_FIX','KB_SCAN','REPORT_GENERATE','REPORT_COMPARE','RECHECK_DIFF',
    'BUILD_VALIDATION','AUTOMATED_TEST','TEST_LOG_COMPARE','ARCHIVE_PROJECT','FLOATING_POINT_ANALYSIS',
    'MEMORY_ORDER_ANALYSIS','AI_MIGRATION','AI_MIGRATION_VERIFY','AI_ENHANCE_SCAN','AI_MIGRATION_OPTIMIZE'
));

ALTER TABLE stored_artifacts DROP CONSTRAINT IF EXISTS stored_artifacts_owner_type_chk;
ALTER TABLE stored_artifacts ADD CONSTRAINT stored_artifacts_owner_type_chk CHECK(owner_type IN (
    'KB_SCAN','DEPENDENCY_ANALYSIS','BUILD_VALIDATION','MIGRATION_REPORT','ARCHIVE','AUTOMATED_TEST',
    'TEST_COMPARISON','SPECIALIZED_ANALYSIS','SOURCE_REVISION','AI_MIGRATION','AI_ENHANCE_SCAN','AI_MIGRATION_OPTIMIZE'
));
