package cn.rvport.backend.ai.migration;

import java.util.UUID;

/** AI_MIGRATION_OPTIMIZE 任务的 inputSnapshot 反序列化形态。 */
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
public record AiMigrationOptimizeInput(UUID projectId, UUID optimizeRunId, UUID migrationRunId,
        UUID verifyRunId, String verifiedHead) {
}
