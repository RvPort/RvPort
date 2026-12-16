package cn.rvport.backend.ai.enhancement;

import cn.rvport.backend.report.review.EnhancementVerdict;
import cn.rvport.backend.report.review.ReportEnhancementSuggestion;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;

/** 技能增强产物（scan-result-enhanced.json）→ 平台建议表桥接（add-ai-enhancement-scan-task 合同 3.1/3.2）。 */
@Service
public class ReportEnhancementBridge {

    public record Bridged(int removedCount, int keepCount, int skippedScopeOut, List<ReportEnhancementSuggestion> suggestions) {}

    /** DSL 薄适配：桥接单测用 jOOQ mock；生产注入 DSLContext。 */
    public interface SuggestionSink {
        void replaceProposals(UUID reportId, List<ReportEnhancementSuggestion> suggestions);
    }

    @org.springframework.stereotype.Component
    public static class DslAdapter implements SuggestionSink {
        private final DSLContext dsl;
        private final ObjectMapper mapper;

        public DslAdapter(DSLContext dsl, ObjectMapper mapper) {
            this.dsl = dsl;
            this.mapper = mapper;
        }

        @Override
        public void replaceProposals(UUID reportId, List<ReportEnhancementSuggestion> suggestions) {
            // 复用既有 repository 的覆盖语义（DELETE PROPOSED + on-conflict do-nothing）
            dsl.execute("delete from report_enhancement_suggestions where report_id=? and state='PROPOSED'", reportId);
            for (var s : suggestions) {
                dsl.execute("""
                    insert into report_enhancement_suggestions(id,report_id,item_id,verdict,confidence,reason,reason_en,source_refs,adjustment,state,source_task_type)
                    values (?,?,?,?,?,?,?,?::jsonb,?::jsonb,'PROPOSED','AI_ENHANCE_SCAN')
                    on conflict (report_id,item_id) do nothing
                    """, UUID.randomUUID(), reportId, s.itemId(), s.verdict().name(), s.confidence(),
                    s.reason(), s.reasonEn(), json(s.sourceRefs()), s.adjustment() == null ? null : json(Map.of(
                        "finding", s.reason())));
            }
        }

        private String json(Object value) {
            try { return new ObjectMapper().writeValueAsString(value); }
            catch (java.io.IOException ex) { throw new IllegalStateException("BRIDGE_JSON_INVALID", ex); }
        }
    }

    private final SuggestionSink sink;
    private final ObjectMapper mapper;

    public ReportEnhancementBridge(SuggestionSink sink, ObjectMapper mapper) {
        this.sink = sink;
        this.mapper = mapper;
    }

    /** verdict 映射：not_needed→REMOVE / needs_migration→KEEP / uncertain→KEEP+复核标记 / scope_out 跳过。 */
    public Bridged bridge(UUID reportId, List<JsonNode> findings) {
        List<ReportEnhancementSuggestion> suggestions = new ArrayList<>();
        int removed = 0;
        int keep = 0;
        int scopeOut = 0;
        for (JsonNode finding : findings) {
            JsonNode review = finding.path("extensions").path("org.rvport.kb-scanner.enhance-review");
            if (review.isMissingNode()) continue;
            String verdict = review.path("verdict").asText("");
            switch (verdict) {
                case "not_needed" -> { suggestions.add(toSuggestion(finding, "REMOVE")); removed++; }
                case "needs_migration" -> { suggestions.add(toSuggestion(finding, "KEEP")); keep++; }
                case "uncertain" -> {
                    var s = toSuggestion(finding, "KEEP");
                    suggestions.add(new ReportEnhancementSuggestion(s.itemId(), s.verdict(), s.confidence(),
                            "[需人工复核] " + s.reason(), "[Needs human review] " + s.reasonEn(),
                            s.sourceRefs(), s.adjustment(), s.state()));
                    keep++;
                }
                default -> scopeOut++; // scope_out：不落建议（diagnostics 已记录）
            }
        }
        sink.replaceProposals(reportId, suggestions);
        return new Bridged(removed, keep, scopeOut, List.copyOf(suggestions));
    }

    /** 技能新增 finding（无 enhance-review 扩展、id 非 input 集合）→ INSERT 建议（附完整 v2 finding JSON）。 */
    public List<ReportEnhancementSuggestion> newFindings(JsonNode enhanced, List<String> inputFindingIds) {
        List<ReportEnhancementSuggestion> inserts = new ArrayList<>();
        for (JsonNode finding : enhanced.path("findings")) {
            String id = finding.path("id").asText("");
            if (inputFindingIds.contains(id) || id.isBlank()) continue;
            if (!finding.path("extensions").path("org.rvport.kb-scanner.enhance-review").isMissingNode()) continue;
            var suggestion = toSuggestion(finding, "INSERT");
            inserts.add(suggestion);
        }
        return inserts;
    }

    /** 单条 finding → 建议记录：evidence(quote/reading) → reason/reasonEn + sourceRefs（finding id 哈希为 itemId——增强任务的条目身份）。 */
    ReportEnhancementSuggestion toSuggestion(JsonNode finding, String verdict) {
        UUID itemId = UUID.nameUUIDFromBytes(finding.path("id").asText().getBytes());
        var review = finding.path("extensions").path("org.rvport.kb-scanner.enhance-review");
        StringBuilder reason = new StringBuilder();
        StringBuilder reasonEn = new StringBuilder();
        List<String> refs = new ArrayList<>();
        if (!review.isMissingNode()) {
            String note = review.path("note").asText("");
            if (!note.isBlank()) reason.append(note).append(" ");
            String category = review.path("reason_category").asText("");
            if (!category.isBlank()) reason.append("[").append(category).append("] ");
            for (JsonNode ev : review.path("evidence")) {
                String quote = ev.path("quote").asText("");
                String reading = ev.path("reading").asText("");
                String lines = ev.path("lines").asText("");
                if (!quote.isBlank()) reason.append("证据：").append(quote).append("（").append(lines).append("）");
                if (!reading.isBlank()) reason.append(reading).append(" ");
                if (!reasonEn.isEmpty()) reasonEn.append(" ");
                reasonEn.append(reading.isBlank() ? quote : reading);
                refs.add(ev.path("source").asText("") + ":" + lines);
            }
        }
        if (reason.isEmpty()) reason.append(finding.path("conclusion").path("suggestion").asText("无补充说明"));
        if (reasonEn.isEmpty()) reasonEn.append(finding.path("conclusion").path("suggestion_en").asText("no note"));
        // INSERT 携带完整 finding JSON 于 adjustment 位（平台确认后取用插入条目）
        Map<String, Object> adjustment = null;
        if ("INSERT".equals(verdict)) adjustment = Map.of("finding", finding.deepCopy().toString());
        return new ReportEnhancementSuggestion(itemId, EnhancementVerdict.valueOf(verdict),
                new BigDecimal("0.80"), reason.toString().trim(), reasonEn.toString().trim(),
                List.copyOf(refs), adjustment == null ? null : new ReportEnhancementSuggestion.Adjustment(
                        adjustment.get("finding") != null ? String.valueOf(adjustment.get("finding")) : null,
                        null, null, null, null),
                "PROPOSED");
    }
}
