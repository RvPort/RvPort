package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 执行器增强产物（scan-result-enhanced.json）→ Reviewed 翻译（AI_ENHANCED 执行器改道合同）：
 * 技能 verdict 四值回译平台复核三值 + 增强建议四值；技能新增 finding → INSERT 建议。
 */
public final class ExecutorEnhancementTranslator {

    private ExecutorEnhancementTranslator() {
    }

    /**
     * manifest 条目 ↔ 技能 finding 的 id 对齐：条目 evidence.finding.id 即技能输入的 finding id
     * （投影时原样保留），因此按 id 直配；input 中不存在的新 id → INSERT 建议。
     */
    public static ReportAiReviewRuntime.Reviewed translate(List<ReviewItemSnapshot> items,
            JsonNode enhanced, ObjectMapper mapper) {
        Map<String, ReviewItemSnapshot> byFindingId = new HashMap<>();
        for (var item : items) {
            var findingId = String.valueOf(
                    ((Map) value(item.originalSnapshot().get("evidence"), "finding"))
                            .getOrDefault("id", ""));
            byFindingId.put(findingId, item);
        }
        var resultMap = new LinkedHashMap<UUID, AiReviewValidator.Result>();
        var enhancements = new ArrayList<ReportEnhancementSuggestion>();
        for (JsonNode finding : enhanced.path("findings")) {
            String findingId = finding.path("id").asText("");
            var item = byFindingId.get(findingId);
            JsonNode review = finding.path("extensions").path("org.rvport.kb-scanner.enhance-review");
            if (item != null && !review.isMissingNode()) {
                // 既有条目：verdict 回译 + 增强建议
                String verdict = review.path("verdict").asText("");
                var translated = translateVerdict(verdict);
                var evidenceRefs = List.of("analysis:" + item.id());
                resultMap.put(item.id(), new AiReviewValidator.Result(item.id(), translated,
                        reason(review, "note"), reason(review, "note"), null, null, evidenceRefs));
                var enhancementVerdict = "not_needed".equals(verdict)
                        ? EnhancementVerdict.REMOVE : EnhancementVerdict.KEEP;
                var confidence = "uncertain".equals(verdict) ? new BigDecimal("0.50") : new BigDecimal("0.80");
                var prefix = "uncertain".equals(verdict) ? "[需人工复核] " : "";
                enhancements.add(new ReportEnhancementSuggestion(item.id(), enhancementVerdict, confidence,
                        prefix + reason(review, "note"), prefix + reason(review, "note"),
                        evidenceRefs, null, "PROPOSED"));
            } else if (item == null && !findingId.isBlank()) {
                // 技能新增 finding → INSERT 建议（完整 finding 体）
                var body = mapper.valueToTree(finding).toString();
                enhancements.add(new ReportEnhancementSuggestion(
                        UUID.nameUUIDFromBytes(findingId.getBytes()), EnhancementVerdict.INSERT,
                        new BigDecimal("0.80"), "AI 增强扫描新发现", "New finding from enhancement scan",
                        List.of(), new ReportEnhancementSuggestion.Adjustment(body, null, null, null, null),
                        "PROPOSED"));
            }
        }
        // skipped/未覆盖条目 → INSUFFICIENT_EVIDENCE（复核完整性合同：每条 manifest 条目都要有结论）
        for (var item : items) {
            if (!resultMap.containsKey(item.id())) {
                resultMap.put(item.id(), new AiReviewValidator.Result(item.id(),
                        AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE, "增强扫描未覆盖", "Not covered",
                        null, null, List.of("analysis:" + item.id())));
            }
        }
        var results = new ArrayList<>(resultMap.values());
        return new ReportAiReviewRuntime.Reviewed(List.copyOf(results),
                Map.of("execution", "COMPLETED", "protocol", "executor-enhance.v1"),
                List.copyOf(enhancements), false);
    }

    /** 四值 → 三值回译：not_needed→SUSPECTED_FALSE_POSITIVE / needs_migration→CONFIRMED_ISSUE / 其余→INSUFFICIENT。 */
    static AiReviewValidator.Verdict translateVerdict(String verdict) {
        return switch (verdict) {
            case "not_needed" -> AiReviewValidator.Verdict.SUSPECTED_FALSE_POSITIVE;
            case "needs_migration" -> AiReviewValidator.Verdict.CONFIRMED_ISSUE;
            default -> AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE; // uncertain / scope_out / 空
        };
    }

    private static String reason(JsonNode review, String key) {
        var note = review.path(key).asText("");
        var category = review.path("reason_category").asText("");
        var parts = new StringBuilder();
        if (!category.isBlank()) parts.append("[").append(category).append("] ");
        parts.append(note);
        for (JsonNode ev : review.path("evidence")) {
            var quote = ev.path("quote").asText("");
            var reading = ev.path("reading").asText("");
            var lines = ev.path("lines").asText("");
            if (!quote.isBlank()) parts.append(" 证据：").append(quote).append("（").append(lines).append("）");
            if (!reading.isBlank()) parts.append(" ").append(reading);
        }
        return parts.toString().trim();
    }

    private static Object value(Object container, String key) {
        return container instanceof Map<?, ?> map ? map.get(key) : null;
    }
}
