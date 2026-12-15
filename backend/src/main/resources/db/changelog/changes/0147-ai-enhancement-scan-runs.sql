--liquibase formatted sql

--changeset rvport:0147-ai-enhancement-scan-runs
-- 独立增强扫描任务（执行器版）：运行表 + 建议表 verdict 扩 INSERT（技能新增 finding 的插入建议）。
CREATE TABLE ai_enhancement_scan_runs (
    id uuid PRIMARY KEY,
    project_id uuid NOT NULL REFERENCES projects(id),
    scan_run_id uuid NOT NULL REFERENCES kb_scan_runs(id),
    task_id uuid NOT NULL REFERENCES tasks(id),
    source_revision_id uuid REFERENCES source_revisions(id),
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','RUNNING','SUCCEEDED','FAILED','CANCELLED','TIMEOUT')),
    error_code text,
    result_available boolean NOT NULL DEFAULT false,
    result_json_artifact_id uuid,
    created_by uuid NOT NULL REFERENCES users(id),
    created_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz,
    CONSTRAINT ai_enhancement_scan_runs_task_id_key UNIQUE (task_id)
);
CREATE INDEX ai_enhancement_scan_runs_project_created_idx ON ai_enhancement_scan_runs (project_id, created_at DESC);

ALTER TABLE report_enhancement_suggestions DROP CONSTRAINT report_enhancement_suggestions_verdict_check;
ALTER TABLE report_enhancement_suggestions ADD CONSTRAINT report_enhancement_suggestions_verdict_check
    CHECK (verdict IN ('KEEP','REMOVE','ADJUST','INSERT'));
ALTER TABLE report_enhancement_suggestions ADD COLUMN source_task_type text NOT NULL DEFAULT 'REPORT_AI_REVIEW';

ALTER TABLE tasks DROP CONSTRAINT tasks_type_chk;
ALTER TABLE tasks ADD CONSTRAINT tasks_type_chk CHECK(type IN (
    'SOURCE_GIT_SYNC','SOURCE_DEPLOY','ENV_TEST_CONNECTION','ENV_COLLECT','ENV_RUN_SCRIPT',
    'DEPENDENCY_ANALYSIS','DEPENDENCY_AUTO_FIX','KB_SCAN','REPORT_GENERATE','REPORT_COMPARE',
    'RECHECK_DIFF','BUILD_VALIDATION','AUTOMATED_TEST','TEST_LOG_COMPARE','ARCHIVE_PROJECT',
    'FLOATING_POINT_ANALYSIS','MEMORY_ORDER_ANALYSIS','AI_MIGRATION','AI_MIGRATION_VERIFY','AI_ENHANCE_SCAN'));
