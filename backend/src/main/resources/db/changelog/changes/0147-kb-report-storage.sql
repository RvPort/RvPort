--liquibase formatted sql

--changeset rvport:0147-kb-result-versions
ALTER TABLE kb_scan_runs ADD CONSTRAINT kb_run_owner UNIQUE(project_id,source_revision_id,id);

CREATE TABLE kb_result_versions (
    id uuid PRIMARY KEY,
    project_id uuid NOT NULL,
    source_revision_id uuid NOT NULL,
    scan_run_id uuid NOT NULL,
    attempt_id uuid,
    state text NOT NULL CHECK (state IN ('STAGING','PUBLISHED','ABANDONED')),
    finding_count bigint NOT NULL DEFAULT 0,
    occurrence_count bigint NOT NULL DEFAULT 0,
    logical_sha256 text,
    updated_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY(project_id,source_revision_id,scan_run_id)
        REFERENCES kb_scan_runs(project_id,source_revision_id,id) ON DELETE CASCADE,
    UNIQUE(project_id,source_revision_id,scan_run_id,id),
    UNIQUE(scan_run_id,attempt_id)
);
CREATE UNIQUE INDEX kb_one_published ON kb_result_versions(scan_run_id) WHERE state='PUBLISHED';
CREATE INDEX kb_staging_expiry ON kb_result_versions(updated_at) WHERE state<>'PUBLISHED';

-- 新结果的查询列单独暂存，发布时一次 INSERT SELECT 进入 findings。
CREATE TABLE kb_finding_index (
    version_id uuid NOT NULL REFERENCES kb_result_versions(id) ON DELETE CASCADE,
    finding_id uuid NOT NULL,
    ordinal bigint NOT NULL CHECK(ordinal >= 0),
    scanner_id text NOT NULL,
    category text NOT NULL,
    severity text NOT NULL,
    title text NOT NULL,
    description text,
    file_path text,
    line_start integer,
    line_end integer,
    symbol text,
    suggestion text,
    fingerprint text NOT NULL,
    primary_occurrence_id text,
    matched_text text,
    occurrence_count bigint NOT NULL CHECK(occurrence_count >= 0),
    fact_kind text,
    confidence double precision,
    finding_type text,
    actionable boolean,
    blocking boolean,
    reachability text,
    conclusion_status text,
    policy_version text NOT NULL,
    disposition text NOT NULL CHECK(disposition IN ('CANDIDATES','HINTS','EXCLUDED')),
    uncertain boolean NOT NULL,
    evidence_sha256 text NOT NULL,
    legacy_sha256 text,
    PRIMARY KEY(version_id,finding_id),
    UNIQUE(version_id,ordinal)
);
CREATE INDEX kb_index_category ON kb_finding_index(version_id,disposition,finding_id);
ALTER TABLE findings ADD COLUMN storage_version uuid,
    ADD CONSTRAINT kb_new_evidence_empty CHECK(storage_version IS NULL OR evidence IS NULL),
    ADD CONSTRAINT kb_finding_owned FOREIGN KEY(project_id,source_revision_id,scan_run_id,storage_version)
        REFERENCES kb_result_versions(project_id,source_revision_id,scan_run_id,id),
    ADD CONSTRAINT kb_finding_index_fk FOREIGN KEY(storage_version,id)
        REFERENCES kb_finding_index(version_id,finding_id);
CREATE INDEX kb_finding_stable_page ON findings(scan_run_id,severity,file_path,line_start,id);

--changeset rvport:0147-kb-evidence
-- 根、事实、结论、位置和图元素各自一行。先写明细，发布前再校验完整性。
CREATE TABLE kb_evidence_entities (
    version_id uuid NOT NULL REFERENCES kb_result_versions(id) ON DELETE CASCADE,
    finding_id uuid NOT NULL,
    seq bigint NOT NULL CHECK(seq>=0),
    section text NOT NULL,
    field_name text,
    value_seq bigint NOT NULL,
    owner_type text NOT NULL,
    owner_id text NOT NULL,
    local_id text,
    ordinal bigint NOT NULL,
    file_path text,
    line_start integer,
    column_start integer,
    line_end integer,
    column_end integer,
    kind text,
    status text,
    selection_status text,
    configuration text,
    from_step text,
    to_step text,
    PRIMARY KEY(version_id,finding_id,seq)
);
CREATE INDEX kb_evidence_sections ON kb_evidence_entities(version_id,finding_id,section,seq);
CREATE INDEX kb_evidence_child ON kb_evidence_entities(version_id,finding_id,owner_type,owner_id,section,seq);
CREATE UNIQUE INDEX kb_evidence_identity ON kb_evidence_entities(version_id,finding_id,section,local_id)
    WHERE section IN ('STEPS','OCCURRENCES','EDGES','BREAKS');
-- 叶属性各自拥有类型及字段名，数组成员各自拥有原顺序；不保存序列化的容器。
CREATE TABLE kb_evidence_values (
    version_id uuid NOT NULL,
    finding_id uuid NOT NULL,
    seq bigint NOT NULL,
    position integer NOT NULL,
    parent integer,
    section text NOT NULL,
    field_name text,
    value_type text NOT NULL CHECK(value_type IN ('OBJECT','ARRAY','NULL','NUMBER','STRING','BOOLEAN')),
    scalar_value text CHECK(octet_length(scalar_value)<=65536),
    PRIMARY KEY(version_id,finding_id,seq,position),
    FOREIGN KEY(version_id,finding_id,seq)
        REFERENCES kb_evidence_entities(version_id,finding_id,seq) ON DELETE CASCADE
);
CREATE TABLE kb_evidence_text (
    version_id uuid NOT NULL,
    finding_id uuid NOT NULL,
    seq bigint NOT NULL,
    position integer NOT NULL,
    chunk_no integer NOT NULL CHECK(chunk_no>=0),
    content text NOT NULL CHECK(octet_length(content)<=65536),
    byte_length integer GENERATED ALWAYS AS (octet_length(content)) STORED,
    sha256 text NOT NULL,
    PRIMARY KEY(version_id,finding_id,seq,position,chunk_no),
    FOREIGN KEY(version_id,finding_id,seq,position)
        REFERENCES kb_evidence_values(version_id,finding_id,seq,position) ON DELETE CASCADE
);

--changeset rvport:0147-report-snapshots
CREATE TABLE report_storage_versions (
    id uuid PRIMARY KEY,
    report_id uuid NOT NULL,
    project_id uuid NOT NULL,
    source_revision_id uuid NOT NULL,
    state text NOT NULL CHECK(state IN ('STAGING','PUBLISHED','ABANDONED')),
    header jsonb NOT NULL CHECK (NOT jsonb_exists_any(header,ARRAY['items','selection','displayEvidence'])),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(report_id,id),
    FOREIGN KEY(project_id,source_revision_id,report_id)
        REFERENCES report_review_runs(project_id,source_revision_id,report_id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX report_one_storage ON report_storage_versions(report_id) WHERE state='PUBLISHED';
CREATE TABLE report_snapshot_sources (
    version_id uuid NOT NULL REFERENCES report_storage_versions(id) ON DELETE CASCADE,
    ordinal integer NOT NULL,
    source_type text NOT NULL,
    run_id uuid,
    kb_version uuid REFERENCES kb_result_versions(id),
    raw_count bigint NOT NULL,
    candidate_count bigint NOT NULL,
    metadata jsonb NOT NULL CHECK (NOT jsonb_exists_any(metadata,ARRAY['findings','candidates'])),
    PRIMARY KEY(version_id,ordinal),
    UNIQUE(version_id,source_type)
);
CREATE TABLE report_snapshot_files (
    version_id uuid NOT NULL REFERENCES report_storage_versions(id) ON DELETE CASCADE,
    ordinal integer NOT NULL,
    file_key text NOT NULL,
    content_hash text,
    artifact_id uuid REFERENCES stored_artifacts(id),
    metadata jsonb NOT NULL,
    PRIMARY KEY(version_id,ordinal),
    UNIQUE(version_id,file_key)
);
CREATE TABLE report_snapshot_inputs (
    version_id uuid NOT NULL,
    source_ordinal integer NOT NULL,
    ordinal integer NOT NULL,
    input_id uuid NOT NULL,
    candidate_delta jsonb,
    metadata jsonb NOT NULL,
    PRIMARY KEY(version_id,source_ordinal,ordinal),
    FOREIGN KEY(version_id,source_ordinal) REFERENCES report_snapshot_sources(version_id,ordinal) ON DELETE CASCADE
);
CREATE TABLE report_snapshot_items (
    version_id uuid NOT NULL REFERENCES report_storage_versions(id) ON DELETE CASCADE,
    ordinal integer NOT NULL,
    item_id uuid NOT NULL,
    source_type text,
    source_ref_id uuid,
    kb_version uuid,
    identity_hash text NOT NULL,
    evidence_hash text NOT NULL,
    metadata jsonb NOT NULL,
    display_evidence jsonb,
    PRIMARY KEY(version_id,ordinal),
    FOREIGN KEY(kb_version,source_ref_id) REFERENCES kb_finding_index(version_id,finding_id),
    UNIQUE(version_id,item_id)
);
CREATE INDEX report_snapshot_source_ref ON report_snapshot_items(version_id,source_type,source_ref_id);
CREATE INDEX report_snapshot_version_ref ON report_snapshot_items(kb_version,source_ref_id);
CREATE TABLE report_item_migration_state (
    report_id uuid NOT NULL,
    item_id uuid NOT NULL,
    run_id uuid REFERENCES ai_migration_runs(id),
    projection_version bigint NOT NULL,
    state text NOT NULL,
    result_version text,
    publication_operation_id text,
    input_source_revision_id uuid,
    result_commit text,
    PRIMARY KEY(report_id,item_id),
    FOREIGN KEY(report_id,item_id) REFERENCES report_review_items(report_id,id) ON DELETE CASCADE
);

--changeset rvport:0147-storage-migration
-- stored_artifacts.summary 中记录编码和逻辑摘要。物理大小和摘要仍使用原列。
CREATE INDEX kb_artifact_encoding ON stored_artifacts ((summary->>'encoding'))
    WHERE artifact_type='SCAN_RESULT_JSON';
CREATE INDEX kb_member_page ON kb_evidence_entities(version_id,finding_id,owner_type,field_name,ordinal);
CREATE TABLE result_storage_migrations (
    entity_type text NOT NULL CHECK(entity_type IN ('SCAN','REPORT')),
    entity_id uuid NOT NULL,
    target_format integer NOT NULL DEFAULT 2,
    source_version text NOT NULL,
    version_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    phase text NOT NULL CHECK(phase IN ('PENDING','RUNNING','DONE','FAILED','PAUSED')),
    lease_id uuid,
    lease_until timestamptz,
    last_ordinal bigint NOT NULL DEFAULT -1,
    migrated_count bigint NOT NULL DEFAULT 0,
    retry_count integer NOT NULL DEFAULT 0,
    error_code text,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(entity_type,entity_id,target_format,source_version)
);
CREATE INDEX result_storage_pending ON result_storage_migrations(phase,lease_until,updated_at);
CREATE INDEX kb_legacy_hash ON kb_finding_index(legacy_sha256) WHERE legacy_sha256 IS NOT NULL;

--changeset rvport:0147-finding-reads
CREATE VIEW kb_finding_summaries AS
SELECT f.id,f.project_id,f.scan_run_id,f.source_revision_id,f.rule_id,f.category,f.severity,
       f.title,f.description,f.file_path,f.line_start,f.line_end,f.symbol,
       CASE WHEN i.finding_id IS NULL THEN f.evidence
            ELSE jsonb_strip_nulls(jsonb_build_object(
                'schemaVersion','2.0','scannerFindingId',i.scanner_id,'factKind',i.fact_kind,
                'symbol',i.symbol,'matchedText',left(i.matched_text,512),'confidence',i.confidence,
                'findingType',i.finding_type,'actionable',i.actionable,'blocking',i.blocking,
                'archReachability',i.reachability,'conclusionStatus',i.conclusion_status,
                'primaryOccurrenceId',i.primary_occurrence_id,'occurrenceCount',i.occurrence_count,
                'evidenceSha256',i.evidence_sha256,'storageVersion',i.version_id))
       END AS evidence,f.suggestion,f.fingerprint,f.status,f.created_at,i.disposition,i.uncertain,i.blocking
FROM findings f
LEFT JOIN kb_result_versions v ON v.scan_run_id=f.scan_run_id AND v.state='PUBLISHED'
LEFT JOIN kb_finding_index i ON i.version_id=v.id AND i.finding_id=f.id;
