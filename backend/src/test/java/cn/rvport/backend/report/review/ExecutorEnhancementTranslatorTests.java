package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** enhanced.json → Reviewed 翻译：verdict 四值回三值复核 + 增强建议（执行器改道合同）。 */
class ExecutorEnhancementTranslatorTests {

    private final ObjectMapper mapper = new ObjectMapper();
    private final UUID id1 = UUID.randomUUID();
    private final UUID id2 = UUID.randomUUID();

    /** manifest 条目 id ↔ 技能 finding id 的映射由平台维护（projectId 命名空间 UUID ↔ finding 字符串 id）。 */
    private ReviewItemSnapshot item(UUID manifestId, String findingId) {
        var snapshot = Map.<String, Object>of("evidence",
                Map.<String, Object>of("finding", Map.<String, Object>of("id", findingId)));
        return new ReviewItemSnapshot(manifestId, "SCANNER", "KB_FINDING", UUID.randomUUID(), UUID.randomUUID(),
                "i", "e", snapshot, "标题", "Title", "key", "src/a.c", 2, 1, 6, null, "h", null, null,
                new ReviewDecision(ReviewState.PENDING_REVIEW, null, null), null, Map.of(), UUID.randomUUID());
    }

    @Test
    void translatesVerdictsToReviewResultsAndEnhancements() throws Exception {
        var items = List.of(item(id1, "f-1"), item(id2, "f-2"));
        var enhanced = mapper.readTree("""
            {"schemaVersion":"2.0","findings":[
             {"id":"f-1","fact":{},"conclusion":{},
              "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"not_needed",
               "reason_category":"inactive_branch","evidence":[
                {"source":"fact.primaryLocation","lines":"2-6","quote":"#ifdef __ARM_NEON","reading":"守卫分支"}],
               "note":"死代码"}}},
             {"id":"f-2","fact":{},"conclusion":{},
              "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"needs_migration","evidence":[]}}}
            ],"diagnostics":[]}
            """);
        var reviewed = ExecutorEnhancementTranslator.translate(items, enhanced, mapper);
        // not_needed → SUSPECTED_FALSE_POSITIVE（复核结论：疑似误报）；needs_migration → CONFIRMED_ISSUE
        assertThat(reviewed.results()).extracting(r -> r.verdict().name())
                .containsExactly("SUSPECTED_FALSE_POSITIVE", "CONFIRMED_ISSUE");
        assertThat(reviewed.enhancements()).hasSize(2);
        assertThat(reviewed.enhancements().get(0).verdict()).isEqualTo(EnhancementVerdict.REMOVE);
        assertThat(reviewed.enhancements().get(1).verdict()).isEqualTo(EnhancementVerdict.KEEP);
    }

    @Test
    void uncertainMapsToInsufficientEvidenceAndKeepsSuspicion() throws Exception {
        var items = List.of(item(id1, "f-1"));
        var enhanced = mapper.readTree("""
            {"schemaVersion":"2.0","findings":[{"id":"f-1","fact":{},"conclusion":{},
              "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"uncertain","evidence":[]}}}],
             "diagnostics":[]}
            """);
        var reviewed = ExecutorEnhancementTranslator.translate(items, enhanced, mapper);
        assertThat(reviewed.results().get(0).verdict()).isEqualTo(AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE);
        assertThat(reviewed.enhancements().get(0).verdict()).isEqualTo(EnhancementVerdict.KEEP);
    }

    @Test
    void newFindingsCarriedAsInsertEnhancements() throws Exception {
        // 真机 FK 回归：清单外 finding 不再产 INSERT 建议行（item_id FK 引用不存在的
        // report_review_items 行会炸发布）；只计入 novelFindings 摘要，JSON 随产物归档。
        var items = List.of(item(id1, "f-1"));
        var enhanced = mapper.readTree("""
            {"schemaVersion":"2.0","findings":[
             {"id":"f-1","fact":{},"conclusion":{},
              "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"needs_migration","evidence":[]}}},
             {"id":"new-1","fact":{},"conclusion":{"suggestion":"s","suggestion_en":"s"}}
            ],"diagnostics":[]}
            """);
        var reviewed = ExecutorEnhancementTranslator.translate(items, enhanced, mapper);
        assertThat(reviewed.enhancements()).hasSize(1); // 仅 f-1 的 KEEP 建议
        assertThat(reviewed.enhancements().get(0).verdict()).isEqualTo(EnhancementVerdict.KEEP);
        assertThat(reviewed.summary()).containsEntry("novelFindings", 1);
    }

    @Test
    void uncoveredItemsAndEvidenceRendersAndScopeOutCovered() throws Exception {
        // 未覆盖条目 → INSUFFICIENT_EVIDENCE 兜底；evidence quote/reading 渲染；scope_out → KEEP+INSUFFICIENT
        var items = List.of(item(id1, "f-1"), item(id2, "f-2"), item(UUID.randomUUID(), "f-3"));
        var enhanced = mapper.readTree("""
            {"schemaVersion":"2.0","findings":[
             {"id":"f-1","fact":{},"conclusion":{},
              "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"scope_out",
               "reason_category":"scope","note":"范围外","evidence":[
                {"quote":"#ifdef","lines":"1-2","reading":"条件编译"},{"quote":"","reading":""}]}}},
             {"id":"f-2","fact":{},"conclusion":{},
              "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"uncertain","evidence":[]}}},
             {"id":"","extensions":{}}
            ],"diagnostics":[]}
            """);
        var reviewed = ExecutorEnhancementTranslator.translate(items, enhanced, mapper);
        // f-3 未被技能输出覆盖 → INSUFFICIENT 兜底
        assertThat(reviewed.results()).hasSize(3);
        assertThat(reviewed.results().get(2).verdict()).isEqualTo(AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE);
        // scope_out → INSUFFICIENT（回译 default 分支）+ KEEP 建议
        assertThat(reviewed.results().get(0).verdict()).isEqualTo(AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE);
        assertThat(reviewed.enhancements().get(0).verdict()).isEqualTo(EnhancementVerdict.KEEP);
        assertThat(reviewed.enhancements().get(0).reason()).contains("scope").contains("范围外").contains("#ifdef").contains("条件编译");
        // uncertain → KEEP + [需人工复核] 前缀 + 0.50 置信度
        assertThat(reviewed.enhancements().get(1).confidence()).isEqualByComparingTo(new java.math.BigDecimal("0.50"));
        assertThat(reviewed.enhancements().get(1).reason()).startsWith("[需人工复核] ");
        // f-2 原始 verdict uncertain → INSUFFICIENT
        assertThat(reviewed.results().get(1).verdict()).isEqualTo(AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE);
    }
}
