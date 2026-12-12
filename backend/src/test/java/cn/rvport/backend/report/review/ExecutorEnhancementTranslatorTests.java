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
        var items = List.of(item(id1, "f-1"));
        var enhanced = mapper.readTree("""
            {"schemaVersion":"2.0","findings":[
             {"id":"f-1","fact":{},"conclusion":{},
              "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"needs_migration","evidence":[]}}},
             {"id":"new-1","fact":{},"conclusion":{"suggestion":"s","suggestion_en":"s"}}
            ],"diagnostics":[]}
            """);
        var reviewed = ExecutorEnhancementTranslator.translate(items, enhanced, mapper);
        assertThat(reviewed.enhancements()).hasSize(2);
        assertThat(reviewed.enhancements().get(1).verdict()).isEqualTo(EnhancementVerdict.INSERT);
    }
}
