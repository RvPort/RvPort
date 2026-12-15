--liquibase formatted sql

--changeset rvport:0149-frozen-kb-evidence
-- 找不到完全相同的旧扫描时，证据仅属于原报告，不能出现在扫描和 latest 中。
ALTER TABLE kb_result_versions ALTER COLUMN scan_run_id DROP NOT NULL,
    ADD COLUMN frozen_report_id uuid,
    ADD CONSTRAINT kb_one_owner CHECK ((scan_run_id IS NULL) <> (frozen_report_id IS NULL)),
    ADD CONSTRAINT kb_frozen_owner FOREIGN KEY(project_id,source_revision_id,frozen_report_id)
        REFERENCES report_review_runs(project_id,source_revision_id,report_id) ON DELETE CASCADE;
CREATE INDEX kb_report_owned ON kb_result_versions(frozen_report_id) WHERE frozen_report_id IS NOT NULL;
CREATE INDEX kb_reclaimable_artifact ON stored_artifacts(created_at) WHERE owner_type='KB_SCAN';
CREATE INDEX report_migration_legacy ON result_storage_migrations(entity_id,version_id)
    WHERE entity_type='REPORT' AND phase='DONE';

--changeset rvport:0149-compact-review-read
-- 只对已核对并切换的旧数据重定向。人工条目和原始列完整保留，后续迁移状态覆盖冻结值。
CREATE OR REPLACE VIEW report_review_items_current AS
SELECT i.id,i.report_id,i.origin,i.source_type,i.source_run_id,i.source_ref_id,i.identity_hash,i.evidence_hash,
    CASE WHEN m.item_id IS NULL THEN coalesce(f.metadata->'originalSnapshot',i.original_snapshot) ELSE
        (coalesce(f.metadata->'originalSnapshot',i.original_snapshot) - ARRAY['migrationState','migrationRunId','migrationResultVersion',
            'migrationPublicationOperationId','migrationInputSourceRevisionId','migrationResultCommit'])
        || jsonb_strip_nulls(jsonb_build_object('migrationState',m.state,'migrationRunId',m.run_id,
            'migrationResultVersion',m.result_version::bigint,'migrationPublicationOperationId',m.publication_operation_id,
            'migrationInputSourceRevisionId',m.input_source_revision_id,'migrationResultCommit',m.result_commit))
    END AS original_snapshot,
    i.ai_review,i.review_state,i.restore_state,i.exclusion_reason,i.exclusion_reason_en,i.title,i.title_en,
    i.file_key,i.relative_path,i.start_line,i.start_column,i.end_line,i.end_column,i.source_content_hash,i.snippet_hash,
    i.manual_details,i.inheritance,i.created_by,i.created_at
FROM report_review_items i LEFT JOIN report_item_migration_state m ON m.item_id=i.id AND m.report_id=i.report_id
LEFT JOIN report_storage_versions v ON v.report_id=i.report_id AND v.state='PUBLISHED'
LEFT JOIN result_storage_migrations l ON l.version_id=v.id AND l.entity_type='REPORT' AND l.phase='DONE'
LEFT JOIN report_snapshot_items f ON f.version_id=l.version_id AND f.item_id=i.id AND f.kb_version IS NOT NULL;

--changeset rvport:0149-expired-kb-objects
CREATE TABLE kb_expired_objects (
    id uuid PRIMARY KEY,
    bucket text NOT NULL,
    object_key text NOT NULL,
    queued_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(bucket,object_key)
);
