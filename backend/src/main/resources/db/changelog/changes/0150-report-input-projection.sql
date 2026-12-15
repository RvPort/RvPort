--liquibase formatted sql

--changeset rvport:0150-report-input-projection
-- 以固定版本恢复来源正文，避免在 report_inputs 再存一份 sourceDetail 及全部顶层事实。
CREATE VIEW report_input_summaries AS
SELECT i.id,i.report_id,i.input_type,i.input_id,
       CASE WHEN s.item_id IS NULL THEN i.input_snapshot
            ELSE (s.metadata->'originalSnapshot') || jsonb_build_object(
                 'id',s.item_id,'issueTitle',s.metadata->'title','sourceType',s.source_type,
                 'sourceRefId',s.source_ref_id,'sourceDetail',s.metadata->'originalSnapshot',
                 'stableFingerprint',s.identity_hash,'semanticDigest',s.evidence_hash,
                 'identityPath',s.metadata->'relativePath','detectedLevel',s.metadata#>'{originalSnapshot,riskLevel}')
       END AS input_snapshot,
       i.created_at,i.source_type,i.risk_level,i.module_key,i.module_name,i.module_basis,i.module_confidence,
       i.related_module_keys,i.file_key,i.relative_path,i.finding_type,i.line_start,i.line_end,i.column_start,
       i.column_end,i.symbol,i.source_content_hash,i.location_available
FROM report_inputs i LEFT JOIN report_storage_versions v ON v.report_id=i.report_id AND v.state='PUBLISHED'
LEFT JOIN report_snapshot_items s ON s.version_id=v.id AND s.item_id=i.input_id AND s.source_type=i.source_type
       AND s.kb_version IS NOT NULL;
