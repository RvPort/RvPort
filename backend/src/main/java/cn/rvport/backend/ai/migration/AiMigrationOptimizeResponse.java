package cn.rvport.backend.ai.migration;

import cn.rvport.backend.artifact.StoredArtifactView;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** ai_migration_optimize_runs 行 + 关联产物的只读响应（对齐 AiMigrationVerifyResponse 形态）。 */
public record AiMigrationOptimizeResponse(
        UUID id,
        UUID projectId,
        UUID taskId,
        UUID migrationRunId,
        UUID verifyRunId,
        String status,
        Map<String, Object> summary,
        OffsetDateTime createdAt,
        OffsetDateTime startedAt,
        OffsetDateTime finishedAt,
        List<StoredArtifactView> artifacts) {

    public static AiMigrationOptimizeResponse from(AiMigrationOptimizeRunView run,
            List<StoredArtifactView> artifacts) {
        return new AiMigrationOptimizeResponse(run.id(), run.projectId(), run.taskId(),
                run.migrationRunId(), run.verifyRunId(), run.status(), run.summary(),
                run.createdAt(), run.startedAt(), run.finishedAt(), artifacts);
    }
}
