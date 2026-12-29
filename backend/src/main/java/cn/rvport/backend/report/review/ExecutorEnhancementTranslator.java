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

    static ReportAiReviewRuntime.Reviewed reviewed(List<ReviewItemSnapshot> items, JsonNode enhanced,
            ObjectMapper mapper, ReportSourcePreparation.Prepared prepared) throws java.io.IOException {
        var limited=ReportEvidenceCheck.validate(items,enhanced,mapper,prepared);
        var result=translate(items,enhanced,mapper,limited);
        var summary=new LinkedHashMap<>(result.summary());
        summary.put("sourcePreparation",prepared.summary());
        summary.put("sourceEvidenceLimited",limited.size());
        return new ReportAiReviewRuntime.Reviewed(result.results(),summary,result.enhancements());
    }

    private ExecutorEnhancementTranslator() {
    }

    /**
     * 和投影使用相同的扫描器标识，兼容固定版本引用及旧版内嵌证据。
     */
    public static ReportAiReviewRuntime.Reviewed translate(List<ReviewItemSnapshot> items,
            JsonNode enhanced, ObjectMapper mapper) {
        return translate(items,enhanced,mapper,java.util.Set.of());
    }

    private static ReportAiReviewRuntime.Reviewed translate(List<ReviewItemSnapshot> items,
            JsonNode enhanced, ObjectMapper mapper, java.util.Set<String> limited) {
        Map<String, ReviewItemSnapshot> byFindingId = new HashMap<>();
        for (var item : items) {
            var findingId = ExecutorEnhancementProjector.findingId(item);
            if (!findingId.isBlank()) byFindingId.put(findingId, item);
        }
        var resultMap = new LinkedHashMap<UUID, AiReviewValidator.Result>();
        var enhancements = new ArrayList<ReportEnhancementSuggestion>();
        int novelFindings = 0;
        for (JsonNode finding : enhanced.path("findings")) {
            String findingId = finding.path("id").asText("");
            var item = byFindingId.get(findingId);
            JsonNode review = finding.path("extensions").path("org.rvport.kb-scanner.enhance-review");
            if (item != null && !review.isMissingNode()) {
                // 既有条目：verdict 回译 + 增强建议
                boolean missing = limited.contains(findingId);
                String verdict = missing ? "uncertain" : review.path("verdict").asText("");
                String zh = missing ? "固定源码不可核验，缺少独立证据" : reason(review, "note");
                String en = missing ? "Source could not be verified and independent evidence is insufficient" : zh;
                var translated = translateVerdict(verdict);
                var evidenceRefs = List.of("analysis:" + item.id());
                resultMap.put(item.id(), new AiReviewValidator.Result(item.id(), translated,
                        zh, en, null, null, evidenceRefs));
                var enhancementVerdict = "not_needed".equals(verdict)
                        ? EnhancementVerdict.REMOVE : EnhancementVerdict.KEEP;
                var confidence = "uncertain".equals(verdict) ? new BigDecimal("0.50") : new BigDecimal("0.80");
                var prefix = "uncertain".equals(verdict) ? "[需人工复核] " : "";
                enhancements.add(new ReportEnhancementSuggestion(item.id(), enhancementVerdict, confidence,
                        prefix + zh, ("uncertain".equals(verdict) ? "[Review required] " : "") + en,
                        evidenceRefs, null, "PROPOSED"));
            } else if (item == null && !findingId.isBlank()) {
                // 技能新增 finding（骨架遗留或合并去重产生）：不进建议表——建议表 item_id FK
                // 强制引用 report_review_items，新 finding 无条目行（真机 FK 违规教训）。
                // 其完整 JSON 随 enhanced 产物归档（独立链 0148 通道），此处仅计数进摘要。
                novelFindings++;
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
                Map.of("execution", "COMPLETED", "protocol", "executor-enhance.v1",
                        "novelFindings", novelFindings),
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

}
