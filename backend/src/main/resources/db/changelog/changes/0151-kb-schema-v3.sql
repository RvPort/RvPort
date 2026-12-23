--liquibase formatted sql

--changeset rvport:0151-kb-schema-v3
ALTER TABLE kb_result_versions ADD COLUMN schema_version text CHECK(schema_version IN ('2.0','3.0')),
    ADD COLUMN source_manifest_sha256 text, ADD COLUMN input_sha256 text;
ALTER TABLE kb_evidence_entities ADD COLUMN value_owner uuid;
CREATE TABLE kb_version_files (
    version_id uuid REFERENCES kb_result_versions ON DELETE CASCADE,
    file_path text NOT NULL,
    byte_count bigint NOT NULL CHECK(byte_count>=0),
    sha256 text NOT NULL CHECK(sha256 ~ '^[a-f0-9]{64}$'),
    PRIMARY KEY(version_id,file_path)
);
-- 字典的属性沿用分行存储。原始引用与脱敏后引用分别记录。
CREATE TABLE kb_definitions (
    version_id uuid REFERENCES kb_result_versions ON DELETE CASCADE,
    section text CHECK(section IN ('STEPS','EDGES')),
    ref text NOT NULL,
    seq bigint NOT NULL,
    PRIMARY KEY(version_id,section,ref),
    UNIQUE(version_id,seq)
);
CREATE TABLE kb_members (
    version_id uuid REFERENCES kb_result_versions ON DELETE CASCADE,
    finding_id uuid NOT NULL,
    seq bigint NOT NULL,
    section text NOT NULL,
    ref text NOT NULL,
    ordinal bigint NOT NULL,
    PRIMARY KEY(version_id,finding_id,seq),
    UNIQUE(version_id,finding_id,section,ordinal),
    FOREIGN KEY(version_id,finding_id,seq) REFERENCES kb_evidence_entities ON DELETE CASCADE
);
CREATE INDEX kb_v3_refs ON kb_members(version_id,section,ref);
CREATE TABLE kb_step_checks (
    version_id uuid REFERENCES kb_result_versions ON DELETE CASCADE,
    finding_id uuid NOT NULL,
    role text NOT NULL,
    step_id text NOT NULL,
    ordinal bigint NOT NULL
);
CREATE INDEX kb_v3_checks ON kb_step_checks(version_id,finding_id,role,ordinal);

--changeset rvport:0151-kb-schema-v3-summary
CREATE OR REPLACE VIEW kb_finding_summaries AS
SELECT f.id,f.project_id,f.scan_run_id,f.source_revision_id,f.rule_id,f.category,f.severity,
       f.title,f.description,f.file_path,f.line_start,f.line_end,f.symbol,
       CASE WHEN i.finding_id IS NULL THEN f.evidence
            ELSE jsonb_strip_nulls(jsonb_build_object(
                'schemaVersion',coalesce(v.schema_version,'2.0'),'scannerFindingId',i.scanner_id,'factKind',i.fact_kind,
                'symbol',i.symbol,'matchedText',left(i.matched_text,512),'confidence',i.confidence,
                'findingType',i.finding_type,'actionable',i.actionable,'blocking',i.blocking,
                'archReachability',i.reachability,'conclusionStatus',i.conclusion_status,
                'primaryOccurrenceId',i.primary_occurrence_id,'occurrenceCount',i.occurrence_count,
                'evidenceSha256',i.evidence_sha256,'storageVersion',i.version_id))
       END AS evidence,f.suggestion,f.fingerprint,f.status,f.created_at,i.disposition,i.uncertain,i.blocking
FROM findings f
LEFT JOIN kb_result_versions v ON v.scan_run_id=f.scan_run_id AND v.state='PUBLISHED'
LEFT JOIN kb_finding_index i ON i.version_id=v.id AND i.finding_id=f.id;
