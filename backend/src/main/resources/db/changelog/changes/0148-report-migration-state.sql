--liquibase formatted sql

--changeset rvport:0148-report-migration-overlay
ALTER TABLE result_storage_migrations ALTER COLUMN phase SET DEFAULT 'PENDING';
ALTER TABLE result_storage_migrations ALTER COLUMN target_format SET DEFAULT 2;
-- 草稿处置仍由 report_review_items 维护。迁移回写只改变独立投影，冻结的确认项不使用本视图。
CREATE VIEW report_review_items_current AS
SELECT i.id,i.report_id,i.origin,i.source_type,i.source_run_id,i.source_ref_id,i.identity_hash,i.evidence_hash,
    CASE WHEN m.item_id IS NULL THEN i.original_snapshot ELSE
        (i.original_snapshot - ARRAY['migrationState','migrationRunId','migrationResultVersion',
            'migrationPublicationOperationId','migrationInputSourceRevisionId','migrationResultCommit'])
        || jsonb_strip_nulls(jsonb_build_object('migrationState',m.state,'migrationRunId',m.run_id,
            'migrationResultVersion',m.result_version::bigint,'migrationPublicationOperationId',m.publication_operation_id,
            'migrationInputSourceRevisionId',m.input_source_revision_id,'migrationResultCommit',m.result_commit))
    END AS original_snapshot,
    i.ai_review,i.review_state,i.restore_state,i.exclusion_reason,i.exclusion_reason_en,i.title,i.title_en,
    i.file_key,i.relative_path,i.start_line,i.start_column,i.end_line,i.end_column,i.source_content_hash,i.snippet_hash,
    i.manual_details,i.inheritance,i.created_by,i.created_at
FROM report_review_items i LEFT JOIN report_item_migration_state m ON m.item_id=i.id AND m.report_id=i.report_id;

--changeset rvport:0148-report-status-writer splitStatements:false
CREATE FUNCTION write_report_item_migration() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    v jsonb := NEW.original_snapshot;
    run uuid := (v->>'migrationRunId')::uuid;
BEGIN
    IF run IS NOT NULL AND NOT EXISTS(SELECT 1 FROM ai_migration_runs r JOIN report_review_runs rr ON rr.report_id=OLD.report_id
        WHERE r.id=run AND r.project_id=rr.project_id) THEN
        RAISE EXCEPTION 'REPORT_MIGRATION_OWNER_INVALID';
    END IF;
    INSERT INTO report_item_migration_state(report_id,item_id,run_id,projection_version,state,result_version,
        publication_operation_id,input_source_revision_id,result_commit)
    VALUES(OLD.report_id,OLD.id,run,1,v->>'migrationState',v->>'migrationResultVersion',
        v->>'migrationPublicationOperationId',(v->>'migrationInputSourceRevisionId')::uuid,v->>'migrationResultCommit')
    ON CONFLICT(report_id,item_id) DO UPDATE SET
        run_id=excluded.run_id,projection_version=report_item_migration_state.projection_version+1,
        state=excluded.state,result_version=excluded.result_version,
        publication_operation_id=excluded.publication_operation_id,input_source_revision_id=excluded.input_source_revision_id,
        result_commit=excluded.result_commit
    WHERE (report_item_migration_state.run_id IS DISTINCT FROM excluded.run_id
        OR coalesce(report_item_migration_state.result_version::bigint,0)<=coalesce(excluded.result_version::bigint,0))
        AND NOT EXISTS(SELECT 1 FROM ai_migration_runs older JOIN ai_migration_runs newer
            ON (newer.created_at,newer.id)>(older.created_at,older.id)
            WHERE older.id=excluded.run_id AND newer.id=report_item_migration_state.run_id);
    IF NOT FOUND THEN RETURN NULL; END IF;
    RETURN NEW;
END;
$$;

--changeset rvport:0148-report-migration-trigger
CREATE TRIGGER write_report_item_migration INSTEAD OF UPDATE
    ON report_review_items_current FOR EACH ROW EXECUTE FUNCTION write_report_item_migration();
