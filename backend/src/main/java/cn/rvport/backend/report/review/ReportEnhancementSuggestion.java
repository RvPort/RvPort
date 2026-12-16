package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** AI 增强建议（ai-enhance.v1 单条）：形状映射层，业务合法性校验归 ReportEnhancementValidator。 */
public record ReportEnhancementSuggestion(UUID itemId, EnhancementVerdict verdict, BigDecimal confidence,
        String reason, String reasonEn, List<String> sourceRefs, Adjustment adjustment, String state) {

    public record Adjustment(String severity, Boolean actionable, Boolean blocking, String suggestion, String suggestionEn) {}

    public static ReportEnhancementSuggestion fromJson(UUID itemId, JsonNode node) {
        EnhancementVerdict verdict;
        try { verdict = EnhancementVerdict.valueOf(requiredText(node, "verdict")); }
        catch (IllegalArgumentException ex) { throw new IllegalArgumentException("enhancement verdict invalid"); }
        JsonNode confidenceNode = node.get("confidence");
        if (confidenceNode == null || !confidenceNode.isNumber()) throw new IllegalArgumentException("confidence required numeric");
        JsonNode refsNode = node.path("sourceRefs");
        if (!refsNode.isArray()) throw new IllegalArgumentException("sourceRefs must be array");
        List<String> refs = new ArrayList<>();
        refsNode.forEach(ref -> { if (!ref.isTextual()) throw new IllegalArgumentException("sourceRefs element must be string"); refs.add(ref.textValue()); });
        JsonNode adjustmentNode = node.get("adjustment");
        Adjustment adjustment = adjustmentNode == null || adjustmentNode.isNull() ? null : new Adjustment(
                textOrNull(adjustmentNode, "severity"),
                adjustmentNode.has("actionable") && !adjustmentNode.get("actionable").isNull() ? adjustmentNode.get("actionable").asBoolean() : null,
                adjustmentNode.has("blocking") && !adjustmentNode.get("blocking").isNull() ? adjustmentNode.get("blocking").asBoolean() : null,
                textOrNull(adjustmentNode, "suggestion"), textOrNull(adjustmentNode, "suggestionEn"));
        return new ReportEnhancementSuggestion(itemId, verdict, confidenceNode.decimalValue(),
                requiredText(node, "reason"), requiredText(node, "reasonEn"), List.copyOf(refs), adjustment, "PROPOSED");
    }

    private static String requiredText(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) throw new IllegalArgumentException(key + " required");
        return value.textValue();
    }

    private static String textOrNull(JsonNode node, String key) {
        JsonNode value = node.get(key);
        return value == null || value.isNull() ? null : value.textValue();
    }
}
