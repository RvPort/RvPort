package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;

/** 增强建议落库：PROPOSED 覆盖式重置 + 人工处置状态机（AI 建议永不自动生效）。 */
@Repository
public class ReportEnhancementRepository {
    private final DSLContext dsl;
    private final ObjectMapper mapper;

    public ReportEnhancementRepository(DSLContext dsl, ObjectMapper mapper) {
        this.dsl = dsl;
        this.mapper = mapper;
    }

    /** 覆盖式重置：先删旧 PROPOSED（重跑以最后一次为准），已 ACCEPTED/OVERTURNED 的历史行保留作审计。 */
    public void replaceProposals(UUID reportId, List<ReportEnhancementSuggestion> suggestions) {
        dsl.execute("delete from report_enhancement_suggestions where report_id=? and state='PROPOSED'", reportId);
        for (var s : suggestions) {
            dsl.execute("""
                insert into report_enhancement_suggestions(id,report_id,item_id,verdict,confidence,reason,reason_en,source_refs,adjustment,state)
                values (?,?,?,?,?,?,?,?::jsonb,?::jsonb,'PROPOSED')
                on conflict (report_id,item_id) do nothing
                """, UUID.randomUUID(), reportId, s.itemId(), s.verdict().name(), s.confidence(),
                s.reason(), s.reasonEn(), json(s.sourceRefs()), s.adjustment() == null ? null : json(s.adjustment()));
        }
    }

    /** 工作台条目装配用：全部现存建议（含已处置，前端按 state 决定渲染）。 */
    public Map<UUID, ReportEnhancementSuggestion> listByReport(UUID reportId) {
        Map<UUID, ReportEnhancementSuggestion> result = new LinkedHashMap<>();
        for (var row : dsl.fetch("""
                select item_id,verdict,confidence,reason,reason_en,source_refs,adjustment,state
                from report_enhancement_suggestions where report_id=? order by item_id
                """, reportId)) {
            var suggestion = fromRow(row);
            if (suggestion != null) result.put(suggestion.itemId(), suggestion);
        }
        return result;
    }

    public Optional<ReportEnhancementSuggestion> suggestionOf(UUID reportId, UUID itemId) {
        var row = dsl.fetchOne("""
                select item_id,verdict,confidence,reason,reason_en,source_refs,adjustment,state
                from report_enhancement_suggestions where report_id=? and item_id=?
                """, reportId, itemId);
        return Optional.ofNullable(row).map(this::fromRow);
    }

    /** PROPOSED→ACCEPTED/OVERTURNED 单行状态机；非 PROPOSED 报冲突（重复处置即审计错误）。 */
    public void decide(UUID reportId, UUID itemId, boolean accept, UUID actor) {
        int updated = dsl.execute("""
            update report_enhancement_suggestions set state=?,decided_by=?,decided_at=now()
            where report_id=? and item_id=? and state='PROPOSED'
            """, accept ? "ACCEPTED" : "OVERTURNED", actor, reportId, itemId);
        if (updated == 0) throw new cn.rvport.backend.common.error.ApiException(HttpStatus.CONFLICT,
                "REPORT_ENHANCEMENT_NOT_PROPOSED", "增强建议不存在或已被处置", Map.of());
    }

    /** 生成面板/报告增强节摘要：verdict×state 计数（removeProposed/adjustAccepted/…）。 */
    public Map<String, Object> summary(UUID reportId) {
        Map<String, Object> summary = new LinkedHashMap<>();
        for (var row : dsl.fetch("""
                select verdict,state,count(*) as cnt from report_enhancement_suggestions
                where report_id=? group by verdict,state
                """, reportId)) {
            String key = row.get("verdict", String.class).toLowerCase() + row.get("state", String.class).charAt(0)
                    + row.get("state", String.class).substring(1).toLowerCase();
            summary.put(key, row.get("cnt", Integer.class));
        }
        return summary;
    }

    private ReportEnhancementSuggestion fromRow(org.jooq.Record row) {
        EnhancementVerdict verdict;
        try { verdict = EnhancementVerdict.valueOf(row.get("verdict", String.class)); }
        catch (IllegalArgumentException ex) { return null; }
        JSONB refs = row.get("source_refs", JSONB.class);
        JSONB adjustment = row.get("adjustment", JSONB.class);
        ReportEnhancementSuggestion.Adjustment adj = null;
        if (adjustment != null) {
            try {
                var node = mapper.readTree(adjustment.data());
                adj = new ReportEnhancementSuggestion.Adjustment(
                        node.has("severity") && !node.get("severity").isNull() ? node.get("severity").asText() : null,
                        node.has("actionable") && !node.get("actionable").isNull() ? node.get("actionable").asBoolean() : null,
                        node.has("blocking") && !node.get("blocking").isNull() ? node.get("blocking").asBoolean() : null,
                        node.has("suggestion") && !node.get("suggestion").isNull() ? node.get("suggestion").asText() : null,
                        node.has("suggestionEn") && !node.get("suggestionEn").isNull() ? node.get("suggestionEn").asText() : null);
            } catch (java.io.IOException ex) { throw new IllegalStateException("REPORT_ENHANCEMENT_STORED_JSON_INVALID", ex); }
        }
        List<String> refList = List.of();
        if (refs != null) {
            try {
                var node = mapper.readTree(refs.data());
                List<String> list = new java.util.ArrayList<>();
                node.forEach(n -> list.add(n.asText()));
                refList = List.copyOf(list);
            } catch (java.io.IOException ex) { throw new IllegalStateException("REPORT_ENHANCEMENT_STORED_JSON_INVALID", ex); }
        }
        return new ReportEnhancementSuggestion(row.get("item_id", UUID.class), verdict,
                row.get("confidence", BigDecimal.class), row.get("reason", String.class), row.get("reason_en", String.class),
                refList, adj, row.get("state", String.class));
    }

    private JSONB json(Object value) {
        try { return JSONB.valueOf(mapper.writeValueAsString(value)); }
        catch (java.io.IOException ex) { throw new IllegalStateException("REPORT_ENHANCEMENT_JSON_INVALID", ex); }
    }
}
