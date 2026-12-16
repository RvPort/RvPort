package cn.rvport.backend.ai.enhancement;

import java.util.UUID;

/** AI_ENHANCE_SCAN 任务的 inputSnapshot 反序列化形态。 */
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
public record AiEnhancementScanInput(UUID projectId, UUID runId, UUID scanRunId, UUID sourceRevisionId) {
}
