package cn.rvport.backend.report.review;

import static org.assertj.core.api.Assertions.assertThat;

import cn.rvport.backend.report.review.ReportMode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 渲染层的迁移状态消费（loop change）：已处置条目退出风险计数、migrationResult 段、模块推导。 */
class ReportReviewRendererTests {
    @Test void manifestFreezesPolicyVersionIncludingLegacyMissingVersion() throws Exception {
        var current=manifest(List.of(),List.of());
        assertThat(renderer.summary(current)).containsEntry("policyVersion",ReportInputSelectionPolicy.POLICY_VERSION);
        var mapper=new ObjectMapper();
        var tree=mapper.valueToTree(current);
        ((com.fasterxml.jackson.databind.node.ObjectNode)tree).put("policyVersion","fixed-prior-policy");
        var fixed=mapper.treeToValue(tree,ReportReviewManifest.class);
        assertThat(renderer.summary(fixed)).containsEntry("policyVersion","fixed-prior-policy");
        ((com.fasterxml.jackson.databind.node.ObjectNode)tree).remove("policyVersion");
        var legacy=mapper.treeToValue(tree,ReportReviewManifest.class);
        assertThat(legacy.policyVersion()).isNull();
        assertThat(renderer.summary(legacy)).containsEntry("policyVersion","report-input-v2");
    }

    final UUID project=UUID.randomUUID(), source=UUID.randomUUID(), run=UUID.randomUUID();
    final ReportReviewRenderer renderer=new ReportReviewRenderer(new ObjectMapper());

    ReviewItemSnapshot item(String origin, String type, String path, Map<String,Object> original) {
        return new ReviewItemSnapshot(UUID.randomUUID(),origin,type,UUID.randomUUID(),UUID.randomUUID(),
                "idh","evh",original,"标题","Title","key",path,2,1,4,null,"hash",null,null,
                new ReviewDecision(ReviewState.PENDING_REVIEW,null,null),null,
                Map.of("inherited",false,"reasonCode","NEW_ITEM"),UUID.randomUUID());
    }

    ReportReviewManifest manifest(List<ReviewItemSnapshot> items, List<ReportInputSelectionPolicy.Source> sources) {
        return new ReportReviewManifest(project,source,"ctx",ReportMode.STANDARD,
                new ReportInputSelectionPolicy.Selection(project,source,"ctx",sources),
                new ReportSourceSnapshotService.Manifest(source,"digest",List.of(),null),items,null,null);
    }

    ReportInputSelectionPolicy.Source kbSource(Map<String,Object> execution) {
        return new ReportInputSelectionPolicy.Source("KB_FINDING",run,"SUCCEEDED","v1",null,execution,
                List.of(Map.of("id",run)),List.of(Map.of("id",run)));
    }

    @Test @SuppressWarnings("unchecked") void migratedItemsExitRiskCountsAndMigrationResultExposesRunSummary() {
        var migrated=item("SCANNER","KB_FINDING","src/a.c",new LinkedHashMap<>(Map.of("riskLevel","HIGH","migrationState","MIGRATED")));
        var noWork=item("SCANNER","KB_FINDING","src/b.c",Map.of("riskLevel","CRITICAL","migrationState","MIGRATION_NO_WORK"));
        var open=item("SCANNER","DEPENDENCY_RESULT","root.c",Map.of("riskLevel","MEDIUM"));
        var manual=item("MANUAL",null,"src/a.c",Map.of("k",1));
        var migration=new ReportInputSelectionPolicy.Source("AI_MIGRATION_RESULT",run,"SUCCEEDED",null,null,
                Map.of("itemCount",3,"doneCount",2,"pendingCount",1,"latestExecution",Map.of("id",run,"status","SUCCEEDED")),List.of(),List.of());
        var kb=new ReportInputSelectionPolicy.Source("KB_FINDING",run,"SUCCEEDED","v1",null,
                Map.of("latestExecution",Map.of("id",run,"status","SUCCEEDED","reasonCode","OK"),
                        "summary",Map.of("inputOrigin","ARCHIVE","coverage",Map.of("plannedTuCount",2))),
                List.of(),List.of());
        var m=manifest(List.of(migrated,noWork,open,manual),List.of(kb,migration));
        var s=renderer.summary(m);
        assertThat(s.get("migratedCount")).isEqualTo(2L);
        assertThat(s.get("migrationStateApplied")).isEqualTo(true);
        assertThat(s.get("formalRiskCount")).isEqualTo(1L);
        assertThat((Map<String,Object>)s.get("riskCounts")).containsEntry("MEDIUM",1L).doesNotContainKeys("HIGH","CRITICAL");
        assertThat(s.get("codeModuleCount")).isEqualTo(0L);
        assertThat(s.get("dependencyAnalysisInputCount")).isEqualTo(1L);
        assertThat(s.get("highRiskIssueCount")).isEqualTo(0L);
        assertThat(renderer.overallRisk(m)).isEqualTo("MEDIUM");
        var doc=renderer.document(UUID.randomUUID(),m,new ReportAiReviewRuntime.Reviewed(List.of(),Map.of("execution","STANDARD")));
        assertThat((Map<String,Object>)doc.get("migrationResult")).containsEntry("available",true).containsEntry("runId",run)
                .containsEntry("itemCount",3).containsEntry("doneCount",2).containsEntry("pendingCount",1);
        var kbView=renderer.sources(m).stream().filter(x->"KB_FINDING".equals(x.get("type"))).findFirst().orElseThrow();
        assertThat((Map<String,Object>)kbView.get("latestExecution")).containsEntry("status","SUCCEEDED");
        assertThat(kbView.get("inputOrigin")).isEqualTo("ARCHIVE");
        assertThat(renderer.json(doc)).isNotEmpty();
        assertThat(renderer.html(doc)).contains("结果评估报告");
    }

    @Test @SuppressWarnings("unchecked") void migrationResultSectionStaysStableWithoutRunOrExecution() {
        var plain=item("SCANNER","KB_FINDING","src/a.c",Map.of("riskLevel","LOW"));
        var withoutSource=renderer.document(UUID.randomUUID(),manifest(List.of(plain),List.of()),
                new ReportAiReviewRuntime.Reviewed(List.of(),Map.of()));
        assertThat(withoutSource.containsKey("migrationResult")).isFalse();
        var unavailable=new ReportInputSelectionPolicy.Source("AI_MIGRATION_RESULT",null,null,null,null,Map.of(),List.of(),List.of());
        var doc=renderer.document(UUID.randomUUID(),manifest(List.of(plain),List.of(unavailable)),
                new ReportAiReviewRuntime.Reviewed(List.of(),Map.of()));
        assertThat((Map<String,Object>)doc.get("migrationResult")).containsEntry("available",false)
                .containsEntry("itemCount",0).containsEntry("doneCount",0).containsEntry("pendingCount",0);
        assertThat(renderer.summary(manifest(List.of(plain),List.of())).get("migratedCount")).isEqualTo(0L);
        assertThat(renderer.summary(manifest(List.of(plain),List.of())).get("migrationStateApplied")).isEqualTo(false);
    }
    @Test @SuppressWarnings("unchecked") void documentCarriesEnhancementSummaryWithRemovedItems() {
        var kept=item("SCANNER","KB_FINDING","src/k.c",Map.of("riskLevel","LOW"));
        var removed=item("SCANNER","KB_FINDING","src/r.c",Map.of("riskLevel","HIGH"));
        var adjustment=new ReportEnhancementSuggestion.Adjustment("low",null,null,"降级","Downgrade");
        var enhancements=List.of(
                new ReportEnhancementSuggestion(kept.id(),EnhancementVerdict.KEEP,new java.math.BigDecimal("0.9"),"成立","holds",List.of(),null,"PROPOSED"),
                new ReportEnhancementSuggestion(removed.id(),EnhancementVerdict.REMOVE,new java.math.BigDecimal("0.8"),"误报","false positive",List.of("source:key:hash:1-1"),null,"PROPOSED"),
                new ReportEnhancementSuggestion(UUID.randomUUID(),EnhancementVerdict.ADJUST,new java.math.BigDecimal("0.85"),"降级","Downgrade",List.of("source:key:hash:2-2"),adjustment,"PROPOSED"));
        var doc=renderer.document(UUID.randomUUID(),manifest(List.of(kept,removed),List.of()),
                new ReportAiReviewRuntime.Reviewed(List.of(),Map.of("execution","COMPLETED"),enhancements));
        var summary=(Map<String,Object>)doc.get("enhancementSummary");
        assertThat(summary).isNotNull();
        var counts=(Map<String,Object>)summary.get("counts");
        assertThat(counts).containsEntry("KEEP",1L).containsEntry("REMOVE",1L).containsEntry("ADJUST",1L);
        var removedList=(List<Map<String,Object>>)summary.get("removed");
        assertThat(removedList).hasSize(1);
        assertThat(removedList.getFirst()).containsEntry("itemId",removed.id()).containsEntry("title","标题").containsEntry("reason","误报");
        assertThat(renderer.json(doc)).isNotEmpty();
        assertThat(renderer.html(doc)).contains("AI 增强");
    }
    @Test void emptyEnhancementsStillRenderStableSummarySection() {
        var doc=renderer.document(UUID.randomUUID(),manifest(List.of(),List.of()),
                new ReportAiReviewRuntime.Reviewed(List.of(),Map.of()));
        var summary=(Map<String,Object>)doc.get("enhancementSummary");
        assertThat(summary).isNotNull();
        assertThat((Map<String,Object>)summary.get("counts")).containsEntry("KEEP",0L).containsEntry("REMOVE",0L).containsEntry("ADJUST",0L);
        assertThat((List<?>)summary.get("removed")).isEmpty();
    }
}
