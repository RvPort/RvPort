package cn.rvport.backend.ai.migration;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/** ai_migration_optimize_runs 行的只读视图（对齐 AiMigrationVerifyRunView 形态）。 */
public record AiMigrationOptimizeRunView(
        UUID id,
        UUID projectId,
        UUID taskId,
        UUID migrationRunId,
        UUID verifyRunId,
        String status,
        Map<String, Object> summary,
        OffsetDateTime createdAt,
        OffsetDateTime startedAt,
        OffsetDateTime finishedAt) {
}
