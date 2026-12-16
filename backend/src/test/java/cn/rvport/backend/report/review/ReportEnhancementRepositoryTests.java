package cn.rvport.backend.report.review;

import static org.assertj.core.api.Assertions.*;

import cn.rvport.backend.testfixture.JooqMockDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;

class ReportEnhancementRepositoryTests {
    private final ObjectMapper mapper = new ObjectMapper();

    private ReportEnhancementSuggestion suggestion(UUID itemId, EnhancementVerdict verdict) {
        return new ReportEnhancementSuggestion(itemId, verdict, new java.math.BigDecimal("0.85"),
                "理由", "Reason", List.of("source:key:hash:1-1"),
                verdict == EnhancementVerdict.ADJUST
                        ? new ReportEnhancementSuggestion.Adjustment("low", null, null, "s", "s") : null,
                "PROPOSED");
    }

    @Test void replaceProposalsDeletesStaleAndInsertsFresh() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();
            db.enqueueRows(1); // delete
            db.enqueueRows(1); // insert
            repo.replaceProposals(report,List.of(suggestion(UUID.randomUUID(),EnhancementVerdict.KEEP)));
            assertThat(db.executions().get(0).sql()).contains("delete from report_enhancement_suggestions","state='PROPOSED'");
            assertThat(db.lastExecution().sql()).contains("insert into report_enhancement_suggestions","on conflict","do nothing");
            db.verifyComplete();
        }
    }

    @Test void replaceProposalsKeepsAcceptedHistory() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();
            db.enqueueRows(1);db.enqueueRows(1);
            repo.replaceProposals(report,List.of(suggestion(UUID.randomUUID(),EnhancementVerdict.REMOVE)));
            assertThat(db.executions().get(0).sql()).contains("state='PROPOSED'"); // 只删 PROPOSED
            db.verifyComplete();
        }
    }

    @Test void decideAcceptsProposedOnce() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();var item=UUID.randomUUID();var actor=UUID.randomUUID();
            db.enqueueRows(1);
            repo.decide(report,item,true,actor);
            assertThat(db.lastExecution().sql()).contains("state=?","state='PROPOSED'");
            assertThat(db.lastExecution().bindings()).containsExactly("ACCEPTED",actor,report,item);
            db.enqueueRows(0);
            assertThatThrownBy(()->repo.decide(report,item,true,actor))
                    .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                    .satisfies(ex->assertThat(((cn.rvport.backend.common.error.ApiException)ex).code()).isEqualTo("REPORT_ENHANCEMENT_NOT_PROPOSED"));
            db.verifyComplete();
        }
    }

    @Test void listByReportReturnsLatestState() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();var item=UUID.randomUUID();
            var record=db.result(new org.jooq.Field<?>[]{
                    org.jooq.impl.DSL.field("item_id",UUID.class),
                    org.jooq.impl.DSL.field("verdict",String.class),
                    org.jooq.impl.DSL.field("confidence",java.math.BigDecimal.class),
                    org.jooq.impl.DSL.field("reason",String.class),
                    org.jooq.impl.DSL.field("reason_en",String.class),
                    org.jooq.impl.DSL.field("source_refs",org.jooq.JSONB.class),
                    org.jooq.impl.DSL.field("adjustment",org.jooq.JSONB.class),
                    org.jooq.impl.DSL.field("state",String.class)},
                new Object[]{item,"REMOVE",new java.math.BigDecimal("0.8"),"误报","false positive",
                    org.jooq.JSONB.valueOf("[\"source:key:hash:1-1\"]"),null,"PROPOSED"});
            db.enqueueResult(record);
            var byItem=repo.listByReport(report);
            assertThat(byItem).containsKey(item);
            assertThat(byItem.get(item).verdict()).isEqualTo(EnhancementVerdict.REMOVE);
            assertThat(db.lastExecution().sql()).contains("report_enhancement_suggestions","report_id=?");
            db.verifyComplete();
        }
    }

    @Test void summaryCountsVerdictsAndStates() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();
            var record=db.result(new org.jooq.Field<?>[]{
                    org.jooq.impl.DSL.field("verdict",String.class),
                    org.jooq.impl.DSL.field("state",String.class),
                    org.jooq.impl.DSL.field("cnt",Integer.class)},
                new Object[]{"REMOVE","PROPOSED",2},
                new Object[]{"ADJUST","ACCEPTED",1},
                new Object[]{"KEEP","PROPOSED",3});
            db.enqueueResult(record);
            var summary=repo.summary(report);
            assertThat(summary).containsEntry("removeProposed",2).containsEntry("adjustAccepted",1).containsEntry("keepProposed",3);
            db.verifyComplete();
        }
    }

    @Test void fromRowMapsNullJsonbUnknownVerdictAndAdjustmentVariants() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();
            var fields=new org.jooq.Field<?>[]{
                    org.jooq.impl.DSL.field("item_id",UUID.class),
                    org.jooq.impl.DSL.field("verdict",String.class),
                    org.jooq.impl.DSL.field("confidence",java.math.BigDecimal.class),
                    org.jooq.impl.DSL.field("reason",String.class),
                    org.jooq.impl.DSL.field("reason_en",String.class),
                    org.jooq.impl.DSL.field("source_refs",org.jooq.JSONB.class),
                    org.jooq.impl.DSL.field("adjustment",org.jooq.JSONB.class),
                    org.jooq.impl.DSL.field("state",String.class)};
            // null refs + adjustment null; unknown verdict row must be skipped (defensive)
            var record=db.result(fields,
                new Object[]{UUID.randomUUID(),"KEEP",new java.math.BigDecimal("0.5"),"r","e",null,null,"PROPOSED"},
                new Object[]{UUID.randomUUID(),"WEIRD",new java.math.BigDecimal("0.5"),"r","e",null,null,"PROPOSED"});
            db.enqueueResult(record);
            var byItem=repo.listByReport(report);
            assertThat(byItem).hasSize(1);
            var only=byItem.values().iterator().next();
            assertThat(only.sourceRefs()).isEmpty();
            assertThat(only.adjustment()).isNull();
            db.verifyComplete();
        }
    }

    @Test void fromRowParsesFullAdjustmentJson() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();
            var fields=new org.jooq.Field<?>[]{
                    org.jooq.impl.DSL.field("item_id",UUID.class),
                    org.jooq.impl.DSL.field("verdict",String.class),
                    org.jooq.impl.DSL.field("confidence",java.math.BigDecimal.class),
                    org.jooq.impl.DSL.field("reason",String.class),
                    org.jooq.impl.DSL.field("reason_en",String.class),
                    org.jooq.impl.DSL.field("source_refs",org.jooq.JSONB.class),
                    org.jooq.impl.DSL.field("adjustment",org.jooq.JSONB.class),
                    org.jooq.impl.DSL.field("state",String.class)};
            var item=UUID.randomUUID();
            var record=db.result(fields, new Object[]{item,"ADJUST",new java.math.BigDecimal("0.7"),"r","e",
                    org.jooq.JSONB.valueOf("[\"source:a:1\"]"),
                    org.jooq.JSONB.valueOf("{\"severity\":\"low\",\"actionable\":false,\"blocking\":true,\"suggestion\":\"s\",\"suggestionEn\":\"s\"}"),
                    "ACCEPTED"});
            db.enqueueResult(record);
            var s=repo.listByReport(report).get(item);
            assertThat(s.state()).isEqualTo("ACCEPTED");
            assertThat(s.sourceRefs()).containsExactly("source:a:1");
            assertThat(s.adjustment().actionable()).isFalse();
            assertThat(s.adjustment().blocking()).isTrue();
            db.verifyComplete();
        }
    }

    @Test void replaceProposalsBindsNullAdjustmentForKeep() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();
            db.enqueueRows(1);db.enqueueRows(1);
            repo.replaceProposals(report,List.of(suggestion(UUID.randomUUID(),EnhancementVerdict.KEEP)));
            assertThat(db.lastExecution().bindings()).anyMatch(java.util.Objects::isNull);
            db.verifyComplete();
        }
    }

    @Test void decideOverturnsProposedOnce() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();var item=UUID.randomUUID();var actor=UUID.randomUUID();
            db.enqueueRows(1);
            repo.decide(report,item,false,actor);
            assertThat(db.lastExecution().bindings()).containsExactly("OVERTURNED",actor,report,item);
            db.verifyComplete();
        }
    }

    @Test void summaryEmptyReportYieldsEmptyMap() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();
            var fields=new org.jooq.Field<?>[]{
                    org.jooq.impl.DSL.field("verdict",String.class),
                    org.jooq.impl.DSL.field("state",String.class),
                    org.jooq.impl.DSL.field("cnt",Integer.class)};
            db.enqueueResult(db.result(fields));
            assertThat(repo.summary(report)).isEmpty();
            db.verifyComplete();
        }
    }

    @Test void fromRowHandlesMissingAdjustmentKeys() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();
            var fields=new org.jooq.Field<?>[]{
                    org.jooq.impl.DSL.field("item_id",UUID.class),
                    org.jooq.impl.DSL.field("verdict",String.class),
                    org.jooq.impl.DSL.field("confidence",java.math.BigDecimal.class),
                    org.jooq.impl.DSL.field("reason",String.class),
                    org.jooq.impl.DSL.field("reason_en",String.class),
                    org.jooq.impl.DSL.field("source_refs",org.jooq.JSONB.class),
                    org.jooq.impl.DSL.field("adjustment",org.jooq.JSONB.class),
                    org.jooq.impl.DSL.field("state",String.class)};
            var item=UUID.randomUUID();
            // adjustment object with missing and null keys mixed; refs array present
            var record=db.result(fields, new Object[]{item,"ADJUST",new java.math.BigDecimal("0.6"),"r","e",
                    org.jooq.JSONB.valueOf("[]"),
                    org.jooq.JSONB.valueOf("{\"actionable\":true,\"suggestionEn\":null}"),
                    "PROPOSED"});
            db.enqueueResult(record);
            var s=repo.listByReport(report).get(item);
            assertThat(s.adjustment().severity()).isNull();
            assertThat(s.adjustment().actionable()).isTrue();
            assertThat(s.adjustment().blocking()).isNull();
            assertThat(s.adjustment().suggestion()).isNull();
            assertThat(s.adjustment().suggestionEn()).isNull();
            db.verifyComplete();
        }
    }

    @Test void suggestionOfReturnsEmptyWhenRowAbsent() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();var item=UUID.randomUUID();
            db.enqueueRows(0);
            assertThat(repo.suggestionOf(report,item)).isEmpty();
            db.verifyComplete();
        }
    }

    @Test void summaryMixedVerdictStateKeysAccumulate() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReportEnhancementRepository(db.dsl(),mapper);var report=UUID.randomUUID();
            var fields=new org.jooq.Field<?>[]{
                    org.jooq.impl.DSL.field("verdict",String.class),
                    org.jooq.impl.DSL.field("state",String.class),
                    org.jooq.impl.DSL.field("cnt",Integer.class)};
            db.enqueueResult(db.result(fields,
                new Object[]{"REMOVE","PROPOSED",1},
                new Object[]{"REMOVE","ACCEPTED",2},
                new Object[]{"ADJUST","OVERTURNED",3},
                new Object[]{"KEEP","OVERTURNED",4}));
            var summary=repo.summary(report);
            assertThat(summary).containsEntry("removeProposed",1).containsEntry("removeAccepted",2)
                .containsEntry("adjustOverturned",3).containsEntry("keepOverturned",4);
            db.verifyComplete();
        }
    }
}
