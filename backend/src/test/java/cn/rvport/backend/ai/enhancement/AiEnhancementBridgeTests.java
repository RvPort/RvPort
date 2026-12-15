package cn.rvport.backend.ai.enhancement;

import static org.assertj.core.api.Assertions.assertThat;

import cn.rvport.backend.testfixture.JooqMockDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AiEnhancementBridgeTests {

    private final ObjectMapper mapper = new ObjectMapper();

    private String enhancedDoc(String verdict, String category) {
        return """
            {"findings":[
              {"id":"%s","fact":{"kind":"intrinsic_call","matchedText":"vaddq"},"conclusion":{},
               "extensions":{"org.rvport.kb-scanner.enhance-review":{
                 "verdict":"%s","reason_category":%s,
                 "evidence":[{"source":"occurrences[0].location","lines":"3-5","quote":"vaddq_f32","reading":"命中于守卫分支"}],
                 "note":"审核备注"}}
             }],"diagnostics":[]}
            """.formatted(UUID.randomUUID(), verdict, category == null ? "null" : "\"" + category + "\"");
    }

    private UUID itemIdOf(com.fasterxml.jackson.databind.JsonNode enhanced) {
        return UUID.nameUUIDFromBytes(enhanced.path("findings").get(0).path("id").toString().getBytes());
    }

    @Test
    void bridgesVerdictsPerContract() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var report = UUID.randomUUID();
            var notNeeded = mapper.readTree(enhancedDoc("not_needed", "inactive_branch"));
            var keep = mapper.readTree(enhancedDoc("needs_migration", null));
            var uncertain = mapper.readTree(enhancedDoc("uncertain", null));
            var scopeOut = mapper.readTree(enhancedDoc("scope_out", null));

            db.enqueueRows(1); // delete stale PROPOSED
            db.enqueueRows(1).enqueueRows(1).enqueueRows(1); // three suggestion inserts（每条 SQL 一个响应）
            var result = bridge.bridge(report, List.of(
                    notNeeded.path("findings").get(0), keep.path("findings").get(0),
                    uncertain.path("findings").get(0), scopeOut.path("findings").get(0)));
            // not_needed → REMOVE；needs_migration → KEEP；uncertain → KEEP；scope_out 跳过
            assertThat(result.removedCount()).isEqualTo(1);
            assertThat(result.keepCount()).isEqualTo(2);
            assertThat(result.skippedScopeOut()).isEqualTo(1);
            var sqls = db.executions().stream().map(cn.rvport.backend.testfixture.JooqMockDatabase.Execution::sql).toList();
            assertThat(sqls.get(0)).contains("delete from report_enhancement_suggestions");
            assertThat(sqls.stream().filter(s -> s.contains("insert into report_enhancement_suggestions")).count()).isEqualTo(3);
            assertThat(sqls.stream().filter(s -> s.contains("'AI_ENHANCE_SCAN'") || s.contains("AI_ENHANCE_SCAN")).count()).isEqualTo(3);
        }
    }

    @Test
    void evidenceMapsToReasonAndSourceRefs() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var doc = mapper.readTree(enhancedDoc("not_needed", "inactive_branch"));
            var mapped = bridge.toSuggestion(doc.path("findings").get(0), "REMOVE");
            assertThat(mapped.verdict().name()).isEqualTo("REMOVE");
            assertThat(mapped.reason()).contains("守卫分支").contains("审核备注");
            assertThat(mapped.sourceRefs()).isNotEmpty();
        }
    }

    @Test
    void insertCastsSourceRefsAndAdjustmentToJsonb() throws Exception {
        // 真机回归：source_refs 列是 jsonb，varchar 直插报 "column is of type jsonb but expression
        // is of type character varying"——source_refs 与 adjustment 两个占位都必须带 ::jsonb cast。
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var doc = mapper.readTree(enhancedDoc("not_needed", "inactive_branch"));
            db.enqueueRows(1); // delete stale PROPOSED
            db.enqueueRows(1); // one suggestion insert
            bridge.bridge(UUID.randomUUID(), List.of(doc.path("findings").get(0)));
            var insertSql = db.executions().stream()
                    .map(cn.rvport.backend.testfixture.JooqMockDatabase.Execution::sql)
                    .filter(s -> s.contains("insert into report_enhancement_suggestions"))
                    .findFirst().orElseThrow();
            // 两个 jsonb 列各出现一次 cast；占位总数与绑定数一致（11 列 / 9 个 ? + 2 个字面量）
            assertThat(insertSql).contains("?::jsonb,?::jsonb");
            long placeholders = insertSql.chars().filter(c -> c == '?').count();
            assertThat(placeholders).isEqualTo(9);
        }
    }

    @Test
    void newFindingBridgesAsInsertWithFullBody() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var doc = mapper.readTree("""
                {"findings":[
                  {"id":"new-find-1","fact":{"kind":"intrinsic_call"},"conclusion":{"suggestion":"s","suggestion_en":"s"},
                   "extensions":{"org.rvport.kb-scanner.enhance-new":{}}}
                ],"diagnostics":[]}
                """);
            var inserts = bridge.newFindings(doc, List.of());
            assertThat(inserts).hasSize(1);
            assertThat(inserts.getFirst().verdict().name()).isEqualTo("INSERT");
            assertThat(inserts.getFirst().reason()).isNotBlank();
        }
    }

    @Test
    void notNeededWithoutCategoryAndEmptyEvidenceStillBridges() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var doc = mapper.readTree("""
                {"findings":[{"id":"x","extensions":{"org.rvport.kb-scanner.enhance-review":{
                  "verdict":"not_needed","reason_category":null,"evidence":[],"note":""}}}],"diagnostics":[]}
                """);
            db.enqueueRows(1); // delete stale PROPOSED
            db.enqueueRows(1); // suggestion insert
            var result = bridge.bridge(UUID.randomUUID(), List.of(doc.path("findings").get(0)));
            assertThat(result.removedCount()).isEqualTo(1);
        }
    }

    @Test
    void insertSuggestionCarriesFindingBodyInAdjustment() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var doc = mapper.readTree("""
                {"findings":[{"id":"enh-new-1","fact":{"kind":"macro_invocation"},"conclusion":{"suggestion":"补写 RVV 宏"}}],
                 "diagnostics":[]} 
                """);
            var inserts = bridge.newFindings(doc, List.of("other-id"));
            assertThat(inserts).hasSize(1);
            assertThat(inserts.getFirst().adjustment()).isNotNull();
            assertThat(inserts.getFirst().adjustment().severity()).contains("enh-new-1");
        }
    }

    @Test
    void evidenceVariantsMapAllQuoteReadingCombinations() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var finding = mapper.readTree("""
                {"id":"x","conclusion":{"suggestion":"sg","suggestion_en":"sg"},
                 "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"needs_migration",
                 "evidence":[
                   {"source":"fact.primaryLocation","lines":"1","quote":"","reading":"只有读法"},
                   {"source":"occurrences[0].location","lines":"2","quote":"只有摘录","reading":""}
                 ]}}}
                """);
            var s = bridge.toSuggestion(finding, "KEEP");
            assertThat(s.reason()).contains("只有读法").contains("只有摘录");
        }
    }

    @Test
    void insertSkipsInputIdsAndBlankAndReviewed() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var doc = mapper.readTree("""
                {"findings":[
                 {"id":"in-input","conclusion":{}},
                 {"id":"","conclusion":{}},
                 {"id":"reviewed","extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"KEEP"}},"conclusion":{}},
                 {"id":"real-new","conclusion":{"suggestion":"s","suggestion_en":"s"}}
                ],"diagnostics":[]}
                """);
            var inserts = bridge.newFindings(doc, List.of("in-input"));
            assertThat(inserts).hasSize(1);
            assertThat(inserts.getFirst().itemId()).isEqualTo(UUID.nameUUIDFromBytes("real-new".getBytes()));
        }
    }

    @Test
    void bridgeSkipsFindingsWithoutReviewExtension() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var doc = mapper.readTree("""
                {"findings":[{"id":"no-ext","conclusion":{}}],"diagnostics":[]}
                """);
            db.enqueueRows(1); // delete（无建议 insert）
            var result = bridge.bridge(UUID.randomUUID(), List.of(doc.path("findings").get(0)));
            assertThat(result.removedCount()).isZero();
            assertThat(result.keepCount()).isZero();
            db.verifyComplete();
        }
    }

    @Test
    void toSuggestionHandlesNullFindingInInsertAdjustment() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var finding = mapper.readTree("""
                {"id":"y","conclusion":{"suggestion":"s","suggestion_en":"s"},
                 "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"needs_migration","evidence":[]}}}
                """);
            var s = bridge.toSuggestion(finding, "INSERT");
            assertThat(s.adjustment()).isNotNull();
            assertThat(s.adjustment().severity()).contains("id");
        }
    }

    @Test
    void toSuggestionCoversAllReasonAndEvidenceCombinations() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            // INSERT + 全字段 evidence + note + category
            var insertFinding = mapper.readTree("""
                {"id":"ins-1","conclusion":{"suggestion":"默认建议","suggestion_en":"default"},
                 "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"needs_migration",
                  "reason_category":"inactive_branch","note":"备注",
                  "evidence":[
                   {"source":"fact.primaryLocation","lines":"1-2","quote":"摘录文本","reading":"读法说明"},
                   {"source":"occurrences[0].location","lines":"3","quote":"","reading":"仅读法"},
                   {"source":"occurrences[1].location","lines":"4","quote":"仅摘录","reading":""}
                  ]}}}
                """);
            var s1 = bridge.toSuggestion(insertFinding, "INSERT");
            assertThat(s1.reason()).contains("备注").contains("[inactive_branch]")
                .contains("摘录文本").contains("仅读法").contains("仅摘录");
            assertThat(s1.adjustment()).isNotNull();
            assertThat(s1.adjustment().severity()).contains("ins-1");
            // reason 全空 → fallback 到 conclusion.suggestion
            var fallbackFinding = mapper.readTree("""
                {"id":"ins-2","conclusion":{"suggestion":"回退建议","suggestion_en":"fallback"},
                 "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"REMOVE","evidence":[]}}}
                """);
            var s2 = bridge.toSuggestion(fallbackFinding, "REMOVE");
            assertThat(s2.reason()).isEqualTo("回退建议");
            assertThat(s2.reasonEn()).isEqualTo("fallback");
        }
    }

    @Test
    void bridgeTreatsEmptyVerdictAsScopeOut() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var doc = mapper.readTree("""
                {"findings":[{"id":"x","extensions":{"org.rvport.kb-scanner.enhance-review":{"note":"no verdict"}}}],"diagnostics":[]}
                """);
            db.enqueueRows(1); // delete
            var result = bridge.bridge(UUID.randomUUID(), List.of(doc.path("findings").get(0)));
            assertThat(result.skippedScopeOut()).isEqualTo(1);
            db.verifyComplete();
        }
    }

    @Test
    void insertWithNullFindingKeyAdjustmentHandled() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repo = new ReportEnhancementBridge.DslAdapter(db.dsl(), mapper);
            var bridge = new ReportEnhancementBridge(repo, mapper);
            var finding = mapper.readTree("""
                {"id":"y","conclusion":{"suggestion":"s","suggestion_en":"s"},
                 "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"needs_migration","evidence":[]}}}
                """);
            var s = bridge.toSuggestion(finding, "INSERT");
            assertThat(s.adjustment()).isNotNull();
            assertThat(s.adjustment().severity()).contains("id");
        }
    }
}
