package cn.rvport.backend.report.review;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.report.*;
import cn.rvport.backend.task.TaskStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 对独立、已初始化的验收库验证真实 SQL；夹具在同一事务中回滚。 */
@EnabledIfEnvironmentVariable(named="RVPORT_REPORT_REVIEW_DB_TEST",matches="true")
class ReportReviewDatabaseTests {
    @Test void cancelledTaskFinalizationReleasesReportWithoutOldAttemptPublication() throws Exception {
        try(var conn=DriverManager.getConnection(System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL"),
                System.getenv("RVPORT_MIGRATION_TEST_USERNAME"),System.getenv("RVPORT_MIGRATION_TEST_PASSWORD"))) {
            conn.setAutoCommit(false);
            try {
                var db=DSL.using(conn,SQLDialect.POSTGRES);var mapper=new ObjectMapper().findAndRegisterModules();
                UUID actor=db.fetchOne("select id from users where username='admin'").get(0,UUID.class);
                UUID project=UUID.randomUUID(),source=UUID.randomUUID(),task=UUID.randomUUID(),report=UUID.randomUUID();
                db.execute("insert into projects(id,name,stage,status,created_by) values (?,'cancel fixture','PROJECT_CREATED','ACTIVE',?)",project,actor);
                db.execute("insert into source_revisions(id,project_id,revision_type,is_active,created_by) values (?,?,'ARCHIVE',true,?)",source,project,actor);
                db.execute("insert into tasks(id,project_id,type,status,input_snapshot,created_by) values (?,?,'REPORT_GENERATE','CANCELLED','{}',?)",task,project,actor);
                var reports=new ReportRepository(db,mapper);var reviews=new ReviewWorkspaceRepository(db,mapper);
                reports.createEvaluation(report,project,source,task,"cancel fixture",actor);
                reports.updateStatus(report,TaskStatus.RUNNING,Map.of("phase","REVIEW"));
                var selection=new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of());
                var manifest=new ReportReviewManifest(project,source,"ctx",ReportMode.STANDARD,selection,
                        new ReportSourceSnapshotService.Manifest(source,"digest",List.of(),null),List.of(),null,null);
                reviews.createRun(report,manifest,actor,null);
                var service=new cn.rvport.backend.worker.TaskDomainFinalizationService(
                        new cn.rvport.backend.worker.TaskDomainFinalizationRepository(db),new cn.rvport.backend.task.TaskRepository(db),
                        mock(cn.rvport.backend.task.TaskEventService.class));
                assertThat(service.reconcile(task)).isGreaterThanOrEqualTo(2);
                assertThat(reports.findById(report).orElseThrow().status()).isEqualTo(TaskStatus.CANCELLED);
                assertThat(reviews.activeGeneration(project)).isFalse();
                assertThat(reviews.draft(report)).isEmpty();
                assertThat(service.reconcile(task)).isZero();
            } finally {conn.rollback();}
        }
    }
    @Test void publishThenConfirmAndEditKeepsOriginalFactsAndFrozenConfirmation() throws Exception {
        try(var conn=DriverManager.getConnection(System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL"),
                System.getenv("RVPORT_MIGRATION_TEST_USERNAME"),System.getenv("RVPORT_MIGRATION_TEST_PASSWORD"))) {
            conn.setAutoCommit(false);
            try {
                var db=DSL.using(conn,SQLDialect.POSTGRES);
                var mapper=new ObjectMapper().findAndRegisterModules();
                var reviews=new ReviewWorkspaceRepository(db,mapper);
                var reports=new ReportRepository(db,mapper);
                var sources=mock(ReportInputSelectionPolicy.class);
                var sourceGuard=mock(cn.rvport.backend.source.baseline.SourceReportPublicationGuard.class);
                when(sourceGuard.current(any(),any())).thenReturn(true);
                var publisher=new ReportReviewPublication(reviews,reports,new ReportOrganizationRepository(db,mapper),db,sources,sourceGuard);
                UUID actor=db.fetchOne("select id from users where username='admin'").get(0,UUID.class);
                UUID project=UUID.randomUUID(), source=UUID.randomUUID(), task=UUID.randomUUID(), report=UUID.randomUUID();
                db.execute("insert into projects(id,name,stage,status,created_by) values (?,'review fixture','PROJECT_CREATED','ACTIVE',?)",project,actor);
                db.execute("insert into source_revisions(id,project_id,revision_type,is_active,created_by) values (?,?,'ARCHIVE',true,?)",source,project,actor);
                db.execute("insert into tasks(id,project_id,type,status,input_snapshot,created_by) values (?,?,'REPORT_GENERATE','RUNNING','{}',?)",task,project,actor);
                var sourceRepo=new ReportSourceRepository(db,reviews);
                assertThat(sourceRepo.kb(project,source,UUID.randomUUID(),1,UUID.randomUUID())).isEmpty();
                assertThat(sourceRepo.dependency(project,source,UUID.randomUUID(),1,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID())).isEmpty();
                assertThat(sourceRepo.specialized(project,source,"MEMORY_ORDER",UUID.randomUUID(),null,"AST_ONLY",null)).isEmpty();
                for(var type:List.of("KB_FINDING","DEPENDENCY_RESULT","FLOATING_POINT_FINDING","MEMORY_ORDER_FINDING"))
                    assertThat(sourceRepo.findings(type,UUID.randomUUID())).isEmpty();
                reports.createEvaluation(report,project,source,task,"fixture",actor);
                UUID ref=UUID.randomUUID(), run=UUID.randomUUID();
                Map<String,Object> fact=Map.of("sourceType","KB_FINDING","sourceRunId",run,"sourceRefId",ref,"title","待复核","severity","MEDIUM");
                var selection=new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of(new ReportInputSelectionPolicy.Source(
                        "KB_FINDING",run,"SUCCEEDED","v1",null,Map.of(),List.of(fact),List.of(fact))));
                var fixed=new ReportSourceSnapshotService.Manifest(source,"digest",List.of(),null);
                var items=new ReviewSnapshotFactory(mapper).create(selection,fixed,actor,null,List.of());
                var manifest=new ReportReviewManifest(project,source,"ctx",ReportMode.STANDARD,selection,fixed,items,null,null);
                reviews.lockProject(project); reviews.createRun(report,manifest,actor,null);
                var diagnostic=new ReportAiExecutionFailure(cn.rvport.backend.codexprovider.AgentExecutionFailure.describe(null,
                        "DEEPSEEK_HARNESS",cn.rvport.backend.codexprovider.AgentCliIdentity.unknown(),"NATIVE_ADAPTER"));
                UUID failedAttempt=UUID.randomUUID();diagnostic.context(Map.of("taskId",task,"reportId",report,"attemptId",failedAttempt));
                reports.updateStatus(report,TaskStatus.FAILED,Map.of("errorCode",diagnostic.getMessage(),"diagnostics",diagnostic.diagnostics()));
                reviews.finish(report,"NOT_PUBLISHED",Map.of("execution","FAILED","diagnostics",diagnostic.diagnostics()));
                var stored=mapper.readTree(db.fetchOne("select summary::text from reports where id=?",report).get(0,String.class));
                assertThat(stored.path("diagnostics").path("attemptId").asText()).isEqualTo(failedAttempt.toString());
                assertThat(stored.path("diagnostics").path("exitCode").isNull()).isTrue();
                var aiStored=mapper.readTree(db.fetchOne("select ai_summary::text from report_review_runs where report_id=?",report).get(0,String.class));
                assertThat(aiStored.path("diagnostics")).isEqualTo(stored.path("diagnostics"));
                // 检查点仓库（沙箱批处理链）已随执行器改道移除——该表无新写入方，历史行为不再断言
                var results=List.of(new AiReviewValidator.Result(items.getFirst().id(),AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE,"不足","Insufficient",null,null,List.of()));
                assertThat(reviews.matchesExecution(report,actor,null)).isTrue();
                assertThat(reviews.matchesExecution(report,UUID.randomUUID(),null)).isFalse();
                assertThat(reviews.manifest(report).items().getFirst().id()).isEqualTo(items.getFirst().id());
                when(sources.current(project)).thenReturn(selection);
                var saved=publisher.publish(report,manifest,new ReportAiReviewRuntime.Reviewed(List.of(),Map.of("execution","STANDARD")),
                        Map.of("rawFindingCount",1),"MEDIUM",UUID.randomUUID());
                assertThat(saved.status()).isEqualTo(TaskStatus.SUCCEEDED);
                assertThat(saved.summary()).doesNotContainKey("diagnostics");
                UUID id=items.getFirst().id();
                assertThat(reviews.item(report,id).orElseThrow()).containsEntry("reviewState","PENDING_REVIEW")
                        .containsEntry("hasManualDecision",false);
                var resolver=new CurrentFixListResolver(reviews,sources);
                assertThat(resolver.current(project).reasonCode()).isEqualTo("UNCONFIRMED");
                reviews.updateDecision(report,id,new ReviewDecision(ReviewState.EXCLUDED,ReviewState.PENDING_REVIEW,"不适用"),null);
                assertThat(reviews.advanceDraft(report,0)).isTrue();
                var confirmed=reviews.confirm(reviews.draft(report).orElseThrow(),actor,1,0);
                assertThat(reviews.items(report)).singleElement().satisfies(row ->
                        assertThat(row).containsEntry("hasManualDecision",true));
                assertThat(resolver.require(project,confirmed).reasonCode()).isEqualTo("CONFIRMED_EMPTY");
                reviews.updateDecision(report,id,new ReviewDecision(ReviewState.TO_FIX,null,null),null);
                // 旧确认中的排除不能证明用户在本版显式保留；需要当前处置事件。
                assertThat(reviews.item(report,id).orElseThrow()).containsEntry("hasManualDecision",false);
                reviews.event(report,id,actor,"INCLUDE",2,null,Map.of("reviewState","TO_FIX"));
                assertThat(reviews.item(report,id).orElseThrow()).containsEntry("hasManualDecision",true);
                assertThat(reviews.advanceDraft(report,1)).isTrue();
                assertThat(resolver.current(project).reasonCode()).isEqualTo("NEEDS_CONFIRMATION");
                assertThat(reviews.confirmationItems(report,confirmed)).singleElement().satisfies(r->assertThat(r).containsEntry("reviewState","EXCLUDED"));
                assertThat(db.fetchOne("select input_type from report_inputs where report_id=?",report).get(0,String.class)).isEqualTo("SCAN_FINDING");
                conn.rollback();
                assertThat(db.fetchCount(db.selectFrom("reports").where("id=?",report))).isZero();
            } finally { conn.rollback(); }
        }
    }

    /** markFinished 把快照 id 写在 summary.environmentRefresh 下；读取谓词必须按同一路径命中。 */
    @Test void dependencyRunMatchingReadsSnapshotsFromEnvironmentRefreshSummary() throws Exception {
        try(var conn=DriverManager.getConnection(System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL"),
                System.getenv("RVPORT_MIGRATION_TEST_USERNAME"),System.getenv("RVPORT_MIGRATION_TEST_PASSWORD"))) {
            conn.setAutoCommit(false);
            try {
                var db=DSL.using(conn,SQLDialect.POSTGRES);
                var reviews=new ReviewWorkspaceRepository(db,new ObjectMapper().findAndRegisterModules());
                var sources=new ReportSourceRepository(db,reviews);
                UUID actor=db.fetchOne("select id from users where username='admin'").get(0,UUID.class);
                UUID project=UUID.randomUUID(),source=UUID.randomUUID(),task=UUID.randomUUID();
                UUID build=UUID.randomUUID(),target=UUID.randomUUID(),sourceSnapshot=UUID.randomUUID(),targetSnapshot=UUID.randomUUID();
                db.execute("insert into projects(id,name,stage,status,created_by) values (?,'dependency fixture','PROJECT_CREATED','ACTIVE',?)",project,actor);
                db.execute("insert into source_revisions(id,project_id,revision_type,is_active,created_by) values (?,?,'ARCHIVE',true,?)",source,project,actor);
                db.execute("insert into tasks(id,project_id,type,status,input_snapshot,created_by) values (?,?,'DEPENDENCY_ANALYSIS','SUCCEEDED','{}',?)",task,project,actor);
                UUID credential=UUID.randomUUID(),targetEnv=UUID.randomUUID();
                db.execute("""
                        insert into credentials(id,project_id,owner_user_id,kind,name,encrypted_payload,kms_key_version,status)
                        values (?,?,?,'SSH_PASSWORD','fixture',decode('00','hex'),'v1','ACTIVE')
                        """,credential,project,actor);
                db.execute("""
                        insert into environments(id,project_id,name,role,arch,host,username,credential_id,created_by,status)
                        values (?,?,'target-fixture','TARGET_RISCV','riscv64','fixture-host','fixture',?,?,'AVAILABLE')
                        """,targetEnv,project,credential,actor);
                db.execute("""
                        insert into build_runs(id,project_id,task_id,source_revision_id,environment_id,command,status,build_scope)
                        values (?,?,?,?,?,'exit 0','SUCCEEDED','SOURCE_ONLY')
                        """,build,project,task,source,targetEnv);
                db.execute("""
                        insert into dependency_analysis_runs(id,project_id,task_id,source_revision_id,source_build_run_id,
                          target_environment_id,environment_config_version,status,summary,warnings,finished_at)
                        values (?,?,?,?,?,?,5,'SUCCEEDED',?::jsonb,'[]'::jsonb,now())
                        """,UUID.randomUUID(),project,task,source,build,targetEnv,
                        "{\"total\":1,\"environmentRefresh\":{\"enabled\":true,\"sourceSnapshotId\":\"%s\",\"targetSnapshotId\":\"%s\"}}"
                                .formatted(sourceSnapshot,targetSnapshot));
                assertThat(sources.dependency(project,source,targetEnv,5,build,sourceSnapshot,targetSnapshot)).isPresent();
                assertThat(sources.dependency(project,source,targetEnv,5,build,targetSnapshot,sourceSnapshot)).isEmpty();
                conn.rollback();
            } finally { conn.rollback(); }
        }
    }

    @Test void enhancementAcceptRemoveExcludesWithAiReasonAndAdjustMergesDisplay() throws Exception {
        try(var conn=DriverManager.getConnection(System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL"),
                System.getenv("RVPORT_MIGRATION_TEST_USERNAME"),System.getenv("RVPORT_MIGRATION_TEST_PASSWORD"))) {
            conn.setAutoCommit(false);
            try {
                var db=DSL.using(conn,SQLDialect.POSTGRES);
                var mapper=new ObjectMapper().findAndRegisterModules();
                var reviews=new ReviewWorkspaceRepository(db,mapper);
                var enhancements=new ReportEnhancementRepository(db,mapper);
                UUID actor=db.fetchOne("select id from users where username='admin'").get(0,UUID.class);
                UUID project=UUID.randomUUID(),source=UUID.randomUUID(),task=UUID.randomUUID(),report=UUID.randomUUID();
                db.execute("insert into projects(id,name,stage,status,created_by) values (?,'enhancement db fixture','PROJECT_CREATED','ACTIVE',?)",project,actor);
                db.execute("insert into source_revisions(id,project_id,revision_type,is_active,created_by) values (?,?,'ARCHIVE',true,?)",source,project,actor);
                db.execute("insert into tasks(id,project_id,type,status,input_snapshot,created_by) values (?,?,'REPORT_GENERATE','SUCCEEDED','{}',?)",task,project,actor);
                var reports=new ReportRepository(db,mapper);
                reports.createEvaluation(report,project,source,task,"enhancement fixture",actor);
                UUID removeItem=UUID.randomUUID(),adjustItem=UUID.randomUUID();
                java.util.function.BiFunction<UUID,String,ReviewItemSnapshot> item=(id,path)->new ReviewItemSnapshot(id,"SCANNER","KB_FINDING",
                        source,UUID.randomUUID(),"i"+id,"e"+id,Map.of("riskLevel","HIGH"),"标题","Title","key",path,2,1,4,null,"hash",null,null,
                        new ReviewDecision(ReviewState.PENDING_REVIEW,null,null),null,Map.of(),actor);
                db.execute("insert into report_review_runs(report_id,project_id,source_revision_id,mode,context_hash,manifest,configuration_user_id,generation_sequence,publish_state,active) values (?,?,?,?,?,?::jsonb,?,1,'CURRENT',true)",
                        report,project,source,"STANDARD","db-fixture-hash","{}",actor);
                var manifest=new ReportReviewManifest(project,source,"db-fixture-hash",ReportMode.STANDARD,
                        new ReportInputSelectionPolicy.Selection(project,source,"db-fixture-hash",List.of()),
                        new ReportSourceSnapshotService.Manifest(source,"digest",List.of(),null),
                        List.of(item.apply(removeItem,"src/r.c"),item.apply(adjustItem,"src/a.c")),null,null);
                reviews.initializeDraft(report,true,manifest.items(),List.of());
                reviews.rebuildProjection(report,manifest);
                // 两条 PROPOSED 建议：REMOVE + 部分字段 ADJUST
                enhancements.replaceProposals(report,List.of(
                    new ReportEnhancementSuggestion(removeItem,EnhancementVerdict.REMOVE,new java.math.BigDecimal("0.8"),
                        "源码核实：条件编译分支内不参与编译","Guarded by preprocessor branch",
                        List.of("source:key:hash:1-2"),null,"PROPOSED"),
                    new ReportEnhancementSuggestion(adjustItem,EnhancementVerdict.ADJUST,new java.math.BigDecimal("0.85"),
                        "降级理由","Downgrade reason",List.of("source:key:hash:3"),
                        new ReportEnhancementSuggestion.Adjustment("low",null,null,null,null),"PROPOSED")));
                var policy=mock(ReportInputSelectionPolicy.class);
                when(policy.current(project)).thenReturn(new ReportInputSelectionPolicy.Selection(project,source,"db-fixture-hash",List.of()));
                var service=new ReviewWorkspaceService(reviews,mock(cn.rvport.backend.project.ProjectAccessService.class),
                        policy,new ReportOrganizationRepository(db,mapper),
                        mock(cn.rvport.backend.artifact.StoredArtifactService.class),mapper,enhancements);
                // 接受 REMOVE：条目 EXCLUDED 且 exclusion_reason=AI 理由（真库 UPDATE 路径）
                service.patch(report,new ReviewPatchRequest(0L,List.of(new ReviewPatchRequest.Item(removeItem,ReviewAction.ACCEPT_ENHANCEMENT,null,null))),"k1",actor,false);
                var afterRemove=reviews.item(report,removeItem).orElseThrow();
                assertThat(afterRemove.get("reviewState")).isEqualTo("EXCLUDED");
                assertThat(String.valueOf(afterRemove.get("exclusionReason"))).contains("条件编译分支");
                // 接受部分字段 ADJUST：ai_enhancement 列真实合并，无 NPE 无缺列错误
                var draft2=reviews.draft(report).orElseThrow();
                service.patch(report,new ReviewPatchRequest(draft2.version(),List.of(new ReviewPatchRequest.Item(adjustItem,ReviewAction.ACCEPT_ENHANCEMENT,null,null))),"k2",actor,false);
                var merged=db.fetchOne("select ai_enhancement::text as v from report_review_items where id=?",adjustItem).get("v",String.class);
                assertThat(merged).contains("low").doesNotContain("actionable");
                // 已处置行不被重跑改写（I4）：重放同 id KEEP 建议 → 原行保留
                enhancements.replaceProposals(report,List.of(new ReportEnhancementSuggestion(removeItem,EnhancementVerdict.KEEP,
                        new java.math.BigDecimal("0.9"),"推翻前建议","Overwritten proposal",List.of(),null,"PROPOSED")));
                var kept=db.fetchOne("select verdict::text as v,state::text as s from report_enhancement_suggestions where report_id=? and item_id=?",report,removeItem);
                assertThat(kept.get("s",String.class)).isEqualTo("ACCEPTED");
                assertThat(kept.get("v",String.class)).isEqualTo("REMOVE");
            } finally {conn.rollback();}
        }
    }
}
