package cn.rvport.backend.report.review;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static cn.rvport.backend.report.review.ReviewWorkspaceRepositoryTests.enqueue;
import cn.rvport.backend.testfixture.JooqMockDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

class ReportQueryProjectionTests {
    final UUID report=UUID.randomUUID(),project=UUID.randomUUID(),source=UUID.randomUUID(),id=UUID.randomUUID();
    ReportReviewManifest manifest(Map<String,Object> evidence) {
        return new ReportReviewManifest(project,source,"ctx",ReportMode.STANDARD,null,
            new ReportSourceSnapshotService.Manifest(source,"hash",List.of(new ReportSourceSnapshotService.File("file","a.c","hash",1,null,false,"MISSING")),null),
            List.of(),null,null,null,evidence);
    }
    @Test void pageReadsOnlyBoundedRowsAndChecksProjectionWithoutManifest() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReviewWorkspaceRepository(db.dsl(),new ObjectMapper());
            enqueue(db,Map.of("ready",true));
            enqueue(db,Map.of("total",800L,"pending",799L,"to_fix",1L,"excluded",0L,"manual",0L));
            enqueue(db,Map.of("id",id,"original_snapshot",JSONB.valueOf("{}"),"display_evidence",JSONB.valueOf("[]"),"display_evidence_origin","READ_TIME","has_manual_decision",true));
            var page=repo.page(report,new ReviewItemQuery(80,10,null,null,null,null,null,null,null,null,null,null));
            assertThat(page.page().total()).isEqualTo(800);assertThat(page.summary()).containsEntry("pendingReviewCount",799L);
            assertThat(page.page().items()).singleElement().satisfies(row->assertThat(row).containsEntry("displayEvidenceOrigin","READ_TIME").containsEntry("hasManualDecision",true));
            assertThat(db.lastExecution().sql()).contains("limit ? offset ?","p.created_order asc,i.id asc").doesNotContain("manifest");
            assertThat(db.lastExecution().bindings()).containsExactly(report,10,790L);
            assertThat(db.executions().getFirst().sql())
                    .contains("count(*) from report_review_items i where i.report_id=s.report_id",
                            "count(*) from report_item_query_projections p where p.report_id=s.report_id")
                    .doesNotContain("report_review_items_current");
            assertThat(db.executions()).hasSize(3).allSatisfy(call->assertThat(call.sql()).doesNotContain("manifest"));
            enqueue(db,Map.of("ready",false));
            assertThatThrownBy(()->repo.requireProjection(report)).isInstanceOfSatisfying(cn.rvport.backend.common.error.ApiException.class,
                    ex->assertThat(ex.code()).isEqualTo("REPORT_QUERY_PROJECTION_UNAVAILABLE"));
            enqueue(db,Map.of("query_projection_missing",true));
            assertThatThrownBy(()->repo.item(report,id)).hasMessageContaining("索引");
            db.verifyComplete();
        }
    }
    @Test void rebuildUsesOneSuppliedSnapshotAndBoundedRowsPreservingEvidenceOrigin() throws Exception {
        for(Map<String,Object> evidence:Arrays.asList(null,Map.<String,Object>of(),Map.<String,Object>of("items",Map.of(id.toString(),List.of(Map.of("message","fixed")))))) {
            try(var db=new JooqMockDatabase()) {
                var repo=new ReviewWorkspaceRepository(db.dsl(),new ObjectMapper());db.enqueueRows(1);
                enqueue(db,Map.of("id",id,"original_snapshot",JSONB.valueOf("{\"reasonCode\":\"NEW_ITEM\"}"),"title","中文"));
                db.enqueueRows(1);db.enqueueResult(db.result(new Field<?>[]{DSL.field("id",UUID.class)}));db.enqueueRows(1);
                repo.rebuildProjection(report,manifest(evidence));
                var insert=db.executions().get(2);
                assertThat(insert.bindings()[3]).isEqualTo(evidence!=null && evidence.containsKey("items")?"SNAPSHOT":"READ_TIME");
                assertThat(insert.bindings()[2].toString()).contains(evidence!=null && evidence.containsKey("items")?"fixed":"NEW_ITEM");
                assertThat(db.executions().get(1).sql()).contains("limit 100").doesNotContain("manifest");
                assertThat(db.lastExecution().bindings()).containsExactly(1,report);
                db.verifyComplete();
            }
        }
    }
    @Test void fixedIndexAndCountsNeverReadReportOrItemBodies() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReviewWorkspaceRepository(db.dsl(),new ObjectMapper());
            var row=new LinkedHashMap<String,Object>();row.put("id",id);row.put("source_revision_id",source);row.put("file_key","file");row.put("relative_path","a.c");
            row.put("content_hash","hash");row.put("total_lines",1);row.put("artifact_id",id);row.put("context_available",true);row.put("unavailable_reason","NONE");row.put("created_at",java.time.OffsetDateTime.now());
            enqueue(db,row);assertThat(repo.sourceFiles(report)).singleElement().satisfies(file->assertThat(file.relativePath()).isEqualTo("a.c"));
            var ordered=new LinkedHashMap<String,Object>(); for(String column:List.of("id","report_id","source_revision_id","file_key","relative_path","content_hash","total_lines","artifact_id","context_available","unavailable_reason","created_at")) ordered.put(column,column.equals("report_id")?report:row.get(column));enqueue(db,ordered);assertThat(repo.sourceFile(report,"file")).isPresent();
            assertThat(db.lastExecution().bindings()).containsExactly(report,"file");
            enqueue(db,Map.of("file_key","file","relative_path","a.c","review_state","TO_FIX","count",800L));
            assertThat(repo.fileCounts(report)).singleElement().satisfies(group->assertThat(group).containsEntry("count",800L));
            assertThat(db.executions()).allSatisfy(call->assertThat(call.sql()).doesNotContain("manifest","original_snapshot","ai_review"));
        }
    }
    @Test void invalidPageDoesNotQueryAndEmptyDeepPageRetainsWholeFilteredCounts() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new ReviewWorkspaceRepository(db.dsl(),new ObjectMapper());
            assertThatThrownBy(()->repo.page(report,new ReviewItemQuery(0,50,null,null,null,null,null,null,null,null,null,null)))
                    .isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
            assertThat(db.executions()).isEmpty();
            enqueue(db,Map.of("ready",true));enqueue(db,Map.of("total",3L,"pending",1L,"to_fix",1L,"excluded",1L,"manual",2L));
            db.enqueueResult(db.result(new Field<?>[]{DSL.field("id",UUID.class)}));
            var actual=repo.page(report,new ReviewItemQuery(100,50,null,null,null,null,null,null,null,"body",null,null));
            assertThat(actual.page().items()).isEmpty();assertThat(actual.page().total()).isEqualTo(3);assertThat(actual.page().hasMore()).isFalse();
            assertThat(actual.summary()).containsEntry("manualCount",2L);
            assertThat(db.lastExecution().bindings()).containsExactly(report,"body",50,4950L);
        }
    }
    @Test void startupCoordinatesRechecksAndCommitsOnlyCompleteProjection() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var reviews=mock(ReviewWorkspaceRepository.class);var files=mock(cn.rvport.backend.report.ReportOrganizationRepository.class);
            var manager=mock(PlatformTransactionManager.class);var tx=mock(TransactionStatus.class);when(manager.getTransaction(any())).thenReturn(tx);
            @SuppressWarnings("unchecked") var migration=(org.springframework.beans.factory.ObjectProvider<liquibase.integration.spring.SpringLiquibase>)mock(org.springframework.beans.factory.ObjectProvider.class);
            when(migration.getIfAvailable()).thenAnswer(call->{assertThat(db.executions()).isEmpty();return mock(liquibase.integration.spring.SpringLiquibase.class);});
            var startup=new ReportQueryProjectionStartup(db.dsl(),reviews,files,manager,migration);
            enqueue(db,Map.of("report_id",report,"project_id",project));db.enqueueResult(db.result(new Field<?>[]{DSL.field("report_id",UUID.class)}));
            when(reviews.projectionReady(report)).thenReturn(false,true);var manifest=manifest(null);when(reviews.manifest(report)).thenReturn(manifest);
            var draft=new ReviewWorkspaceRepository.Draft(report,project,source,"ctx","CURRENT",0,0,true,null,null);
            when(reviews.draft(report)).thenReturn(Optional.of(draft));
            startup.afterPropertiesSet();
            verify(migration).getIfAvailable();
            var order=inOrder(reviews,files,manager);order.verify(manager).getTransaction(any());order.verify(reviews).lockProject(project);
            order.verify(reviews).projectionReady(report);order.verify(reviews).manifest(report);order.verify(files).upsertFileContext(any());
            order.verify(reviews).rebuildProjection(report,manifest);order.verify(reviews).projectionReady(report);order.verify(manager).commit(tx);
            clearInvocations(reviews,files,manager);when(reviews.projectionReady(report)).thenReturn(true);
            startup.rebuild(report,project);verify(reviews,never()).manifest(any());verifyNoInteractions(files);
            when(reviews.projectionReady(report)).thenReturn(false);
            assertThatThrownBy(()->startup.rebuild(report,project)).hasMessage("REPORT_QUERY_PROJECTION_INCOMPLETE");verify(manager).rollback(tx);
            when(reviews.draft(report)).thenReturn(Optional.of(draft),Optional.of(new ReviewWorkspaceRepository.Draft(report,project,source,"ctx","CURRENT",1,1,true,null,null)));
            assertThatThrownBy(()->startup.rebuild(report,project)).hasMessage("REPORT_QUERY_PROJECTION_VERSION_CHANGED");
            when(reviews.manifest(report)).thenThrow(new IllegalArgumentException("private report content"));
            assertThatThrownBy(()->startup.rebuild(report,project)).hasMessage("REPORT_QUERY_PROJECTION_REBUILD_FAILED").hasNoCause();
            doThrow(new IllegalArgumentException()).when(reviews).manifest(report);
            assertThatThrownBy(()->startup.rebuild(report,project)).hasMessage("REPORT_QUERY_PROJECTION_REBUILD_FAILED").hasNoCause();
        }
    }
}
