package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 增强输出原子校验（ai-enhance.v1）：任一条违规即整份拒绝，部分结果不能成为成功的增强报告。 */
public final class ReportEnhancementValidator {

    public List<ReportEnhancementSuggestion> validate(List<UUID> expectedItemIds,
            Map<UUID, Set<String>> allowedSourceRefs, JsonNode enhanceResult) {
        if (enhanceResult == null || !enhanceResult.isObject() || !enhanceResult.path("enhancements").isArray()) throw invalid();
        Set<UUID> expected = new HashSet<>(expectedItemIds);
        if (expected.size() != expectedItemIds.size()) throw invalid();
        Map<UUID, ReportEnhancementSuggestion> valid = new LinkedHashMap<>();
        Set<UUID> skipped = new HashSet<>();
        for (JsonNode row : enhanceResult.path("skipped")) {
            if (!row.isObject()) throw invalid();
            UUID id = uuid(row, "findingId");
            if (!expected.contains(id) || valid.containsKey(id) || !skipped.add(id)) throw invalid();
        }
        for (JsonNode row : enhanceResult.path("enhancements")) {
            if (!row.isObject()) throw invalid();
            UUID id = uuid(row, "findingId");
            if (!expected.contains(id) || valid.containsKey(id) || skipped.contains(id)) throw invalid();
            ReportEnhancementSuggestion s = ReportEnhancementSuggestion.fromJson(id, row);
            validateRow(s, allowedSourceRefs.getOrDefault(id, Set.of()));
            valid.put(id, s);
        }
        if (valid.size() + skipped.size() != expected.size()) throw invalid();
        List<ReportEnhancementSuggestion> ordered = new ArrayList<>();
        expectedItemIds.forEach(id -> { if (valid.containsKey(id)) ordered.add(valid.get(id)); });
        return List.copyOf(ordered);
    }

    private void validateRow(ReportEnhancementSuggestion s, Set<String> allowed) {
        if (s.confidence() == null || s.confidence().compareTo(BigDecimal.ZERO) < 0
                || s.confidence().compareTo(BigDecimal.ONE) > 0) throw invalid();
        if (s.reason() == null || s.reason().isBlank() || s.reasonEn() == null || s.reasonEn().isBlank()) throw invalid();
        boolean hasRefs = s.sourceRefs() != null && !s.sourceRefs().isEmpty();
        if (s.verdict() == EnhancementVerdict.KEEP) {
            if (s.adjustment() != null) throw invalid();
            return;
        }
        if (!hasRefs) throw invalid(); // REMOVE/ADJUST 必须有源码引用
        for (String ref : s.sourceRefs()) {
            // 整串精确匹配 allowedEvidence（Ruling Task 4：复用 reader 引用形态 "source:<fileKey>:<hash>:<a>-<b>"，
            // 与 AiReviewValidator 的 evidenceRefs 判定一致；不发明第二套路径引用格式）
            if (!allowed.contains(ref)) throw invalid();
        }
        if (s.verdict() == EnhancementVerdict.REMOVE) {
            if (s.adjustment() != null) throw invalid();
            return;
        }
        // ADJUST
        ReportEnhancementSuggestion.Adjustment a = s.adjustment();
        if (a == null) throw invalid();
        boolean anyField = a.severity() != null || a.actionable() != null || a.blocking() != null || a.suggestion() != null;
        if (!anyField) throw invalid();
        if ((a.suggestion() == null) != (a.suggestionEn() == null)) throw invalid();
    }

    private static UUID uuid(JsonNode row, String key) {
        JsonNode value = row.get(key);
        if (value == null || !value.isTextual()) throw invalid();
        try { return UUID.fromString(value.textValue()); }
        catch (IllegalArgumentException ex) { throw invalid(); }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("REPORT_ENHANCEMENT_OUTPUT_INVALID");
    }
}
