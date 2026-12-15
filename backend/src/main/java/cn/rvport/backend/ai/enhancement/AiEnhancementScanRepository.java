package cn.rvport.backend.ai.enhancement;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

/** 独立增强扫描任务运行表（changeset 0147）。 */
@Repository
public class AiEnhancementScanRepository {
    private final DSLContext dsl;

    public AiEnhancementScanRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public void createRun(UUID runId, UUID projectId, UUID scanRunId, UUID taskId, UUID sourceRevisionId, UUID actor) {
        dsl.execute("""
                insert into ai_enhancement_scan_runs(id,project_id,scan_run_id,task_id,source_revision_id,status,created_by)
                values (?,?,?,?,?,'PENDING',?)
                """, runId, projectId, scanRunId, taskId, sourceRevisionId, actor);
    }

    /** hasActive 排除终态任务防幽灵锁（PR #48 口径）：join tasks 排除终态。 */
    public boolean hasActiveByScanRun(UUID scanRunId) {
        return Boolean.TRUE.equals(dsl.fetchOne("""
                select exists(select 1 from ai_enhancement_scan_runs r join tasks t on t.id=r.task_id
                    where r.scan_run_id=? and t.status in ('PENDING','QUEUED','RUNNING')) as present
                """, scanRunId).get("present", Boolean.class));
    }

    public Optional<Map<String, Object>> findRun(UUID runId) {
        return dsl.fetchOptional("select * from ai_enhancement_scan_runs where id=?", runId).map(this::map);
    }

    public void markRunning(UUID runId) {
        dsl.execute("update ai_enhancement_scan_runs set status='RUNNING' where id=?", runId);
    }

    public void markFinished(UUID runId, String status, String errorCode, boolean resultAvailable, UUID resultArtifactId) {
        dsl.execute("""
                update ai_enhancement_scan_runs set status=?,error_code=?,result_available=?,result_json_artifact_id=?,finished_at=now()
                where id=?
                """, status, errorCode, resultAvailable, resultArtifactId, runId);
    }

    private Map<String, Object> map(org.jooq.Record row) {
        Map<String, Object> result = new LinkedHashMap<>();
        row.intoMap().forEach((key, value) -> result.put(camel(key), value));
        return result;
    }

    private String camel(String key) {
        StringBuilder result = new StringBuilder();
        boolean upper = false;
        for (char ch : key.toCharArray()) {
            if (ch == '_') {
                upper = true;
                continue;
            }
            result.append(upper ? Character.toUpperCase(ch) : ch);
            upper = false;
        }
        return result.toString();
    }
}
