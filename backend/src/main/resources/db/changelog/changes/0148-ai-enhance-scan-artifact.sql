--liquibase formatted sql

--changeset rvport:0148-ai-enhance-scan-artifact
-- 独立增强扫描产物：scan-result-enhanced.json 落 stored_artifacts（ownerType=AI_ENHANCE_SCAN）。
-- 独立链不写建议表（report_id/item_id FK 指向报告域，增强扫描时报告尚不存在——真机 FK 违规教训），
-- 建议的生成推迟到 AI_ENHANCED 报告生成时从本产物投影。
ALTER TABLE stored_artifacts DROP CONSTRAINT stored_artifacts_owner_type_chk;
ALTER TABLE stored_artifacts ADD CONSTRAINT stored_artifacts_owner_type_chk CHECK(owner_type IN (
    'KB_SCAN','DEPENDENCY_ANALYSIS','BUILD_VALIDATION','MIGRATION_REPORT','ARCHIVE','AUTOMATED_TEST',
    'TEST_COMPARISON','SPECIALIZED_ANALYSIS','SOURCE_REVISION','AI_MIGRATION','AI_ENHANCE_SCAN'
));
