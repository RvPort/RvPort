package cn.rvport.backend.database;

import static org.assertj.core.api.Assertions.*;
import java.util.UUID;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 独立 PostgreSQL 上验证迁移重入、延迟引用、跨项目约束及唯一写入者。 */
@EnabledIfEnvironmentVariable(named="RVPORT_SOURCE_BASELINE_DB_TEST",matches="true")
class SourceBaselineMigrationTests {
    @Test void managedIdentityAndLeaseConstraintsSurviveRealDatabaseMigration() throws Exception {
        var dataSource=new DriverManagerDataSource(System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL"),
                System.getenv("RVPORT_MIGRATION_TEST_USERNAME"),System.getenv("RVPORT_MIGRATION_TEST_PASSWORD"));
        var liquibase=new SpringLiquibase();liquibase.setDataSource(dataSource);
        liquibase.setChangeLog("classpath:/db/changelog/db.changelog-master.yaml");
        liquibase.afterPropertiesSet();liquibase.afterPropertiesSet();
        var sql=new JdbcTemplate(dataSource);var transaction=new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        UUID actor=sql.queryForObject("select id from users where username='admin'",UUID.class);
        UUID project=UUID.randomUUID(),revision=UUID.randomUUID(),second=UUID.randomUUID();
        String a="a".repeat(40),b="b".repeat(40);
        sql.update("insert into projects(id,name,stage,status,created_by) values(?,'baseline-migration','PROJECT_CREATED','ACTIVE',?)",project,actor);
        for(UUID id:new UUID[]{revision,second})
            sql.update("insert into source_revisions(id,project_id,revision_type,created_by) values(?,?,'ARCHIVE',?)",id,project,actor);
        transaction.executeWithoutResult(status->{
            sql.update("""
                    insert into source_workspaces(project_id,origin_type,initial_commit,baseline_commit,head_commit,
                      baseline_revision_id,head_revision_id,state,repository_path) values(?,'ARCHIVE',?,?,?,?,?,'READY','private')
                    """,project,a,a,a,revision,revision);
            sql.update("""
                    insert into source_commit_records(project_id,commit_sha,tree_sha,revision_id,sequence,origin,actor_id,summary,summary_en)
                    values(?,?,?,?,1,'IMPORT',?,'初始','Initial')
                    """,project,a,a,revision,actor);
        });
        assertThat(sql.queryForObject("select state from source_workspaces where project_id=?",String.class,project)).isEqualTo("READY");
        var validationWorkspaces=new cn.rvport.backend.source.baseline.SourceWorkspaceRepository(
                org.jooq.impl.DSL.using(new org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy(dataSource),org.jooq.SQLDialect.POSTGRES));
        assertThat(validationWorkspaces.confirmedForValidation(project,revision)).isTrue();
        assertThat(validationWorkspaces.confirmedForValidation(UUID.randomUUID(),revision)).isFalse();
        // 尚未登记为受管理提交的固定历史 revision 保留原验证能力。
        assertThat(validationWorkspaces.confirmedForValidation(project,second)).isTrue();
        assertThatThrownBy(()->sql.update("update source_workspaces set head_revision_id=? where project_id=?",second,project))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(()->sql.update("update source_workspaces set state='BASELINE_PENDING' where project_id=?",project))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        sql.update("""
                insert into source_commit_records(project_id,commit_sha,parent_commit,tree_sha,revision_id,sequence,origin,actor_id,summary,summary_en)
                values(?,?,?,?,?,2,'MANUAL_REPAIR',?,'修复','Repair')
                """,project,b,a,b,second,actor);
        sql.update("update source_workspaces set head_commit=?,head_revision_id=?,state='BASELINE_PENDING',version=2 where project_id=?",b,second,project);
        assertThat(validationWorkspaces.confirmedForValidation(project,revision)).isTrue();
        assertThat(validationWorkspaces.confirmedForValidation(project,second)).isFalse();
        UUID session=UUID.randomUUID();insertSession(sql,session,project,actor,b);
        assertThatThrownBy(()->insertSession(sql,UUID.randomUUID(),project,actor,b))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        sql.update("update source_repair_sessions set status='ABORTED' where id=?",session);
        insertSession(sql,UUID.randomUUID(),project,actor,b);
        UUID confirmation=UUID.randomUUID(),chain=UUID.randomUUID();
        sql.update("""
                insert into source_baseline_confirmations(id,project_id,actor_id,idempotency_key,request_hash,old_commit,new_commit,
                    old_revision_id,new_revision_id,generation,mode,input_snapshot,response)
                values(?,?,?,'key','hash',?,?,?,?,2,'KB_STANDARD','{}','{}')
                """,confirmation,project,actor,a,b,revision,second);
        assertThat(validationWorkspaces.confirmedForValidation(project,second)).isTrue();
        sql.update("""
                insert into source_baseline_analysis_chains(id,project_id,confirmation_id,actor_id,status,input_snapshot,report_guard)
                values(?,?,?,?,'PENDING_KB','{}','{}')
                """,chain,project,confirmation,actor);
        assertThat(validationWorkspaces.currentChain(project)).isEmpty();
        transaction.executeWithoutResult(status->{
            sql.update("update source_workspaces set baseline_generation=2 where project_id=?",project);
            assertThat(validationWorkspaces.currentChain(project).orElseThrow()).containsEntry("chainId",chain)
                    .containsEntry("status","PENDING_KB").doesNotContainKeys("input_snapshot","report_guard");
            assertThat(validationWorkspaces.currentChain(UUID.randomUUID())).isEmpty();
            status.setRollbackOnly();
        });
        sql.update("insert into source_baseline_chain_steps(chain_id,step,status) values(?,'KB','PENDING')",chain);
        assertThatThrownBy(()->sql.update("insert into source_baseline_chain_steps(chain_id,step,status) values(?,'KB','PENDING')",chain))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(sql.queryForObject("select count(*) from source_baseline_chain_steps where chain_id=?",Integer.class,chain)).isEqualTo(1);
        var dsl=org.jooq.impl.DSL.using(dataSource,org.jooq.SQLDialect.POSTGRES);var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var events=new cn.rvport.backend.task.TaskEventRepository(dsl,mapper);
        var source=java.util.Map.<String,Object>of("workspaceVersion",2,"headCommit",b,"baselineCommit",a);
        var event=events.appendSource(project,null,cn.rvport.backend.task.TaskEventType.SOURCE_COMMIT_UPDATED,source,"源码更新","Source updated");
        var replay=events.findByProjectIdAndId(project,event.id()).orElseThrow();
        assertThat(replay.source()).isEqualTo(source);assertThat(replay.messageEn()).isEqualTo("Source updated");
        assertThat(replay.resource()).isEqualTo(event.resource());assertThat(events.listAfter(project,event.id()-1,10)).hasSize(1);
        var confirmations=new cn.rvport.backend.source.baseline.SourceBaselineConfirmationRepository(dsl,mapper);
        assertThat(confirmations.reportGuard(project)).containsEntry("generationSequence",0L).containsEntry("reportId",null);
        var publications=new cn.rvport.backend.source.baseline.SourcePublicationRepository(dsl);
        var publication=new cn.rvport.backend.source.baseline.SourcePublicationRepository.Operation(UUID.randomUUID(),project,session,"operation","hash",
                cn.rvport.backend.source.baseline.SourcePublicationRepository.State.PREPARING,org.jooq.JSONB.valueOf("{}"),null,null);
        publications.begin(publication);assertThat(publications.find(project,session,"operation")).contains(publication);
        assertThat(publications.prepared(publication,org.jooq.JSONB.valueOf("{\"commit\":\"fixed\"}"))).isTrue();
        assertThat(publications.transition(publication,cn.rvport.backend.source.baseline.SourcePublicationRepository.State.REGISTERED,
                org.jooq.JSONB.valueOf("{\"status\":\"PUBLISHED\"}"),null)).isTrue();
        assertThat(publications.find(project,publication.id()).orElseThrow().response().data()).contains("PUBLISHED");
        var repairs=new cn.rvport.backend.source.baseline.SourceRepairRepository(dsl);
        var active=repairs.active(project).orElseThrow();
        assertThat(repairs.heartbeat(active,java.time.OffsetDateTime.now(),java.time.OffsetDateTime.now().plusMinutes(2))).isTrue();
        assertThat(repairs.transition(active,cn.rvport.backend.source.baseline.SourceRepairSession.Status.ABORTED)).isTrue();
        var newSession=new cn.rvport.backend.source.baseline.SourceRepairSession(UUID.randomUUID(),project,actor,null,null,
                cn.rvport.backend.source.baseline.SourceRepairSession.Kind.MANUAL_REPAIR,b,2,2,cn.rvport.backend.source.baseline.SourceRepairSession.Status.ACTIVE,
                java.time.OffsetDateTime.now().plusMinutes(2),"private");
        repairs.insert(newSession,org.jooq.JSONB.valueOf("{\"source\":\"fixed\"}"));
        assertThat(repairs.find(project,newSession.id()).orElseThrow().leaseGeneration()).isEqualTo(2);
        var workspace=new cn.rvport.backend.source.baseline.SourceWorkspaceRepository(dsl).find(project).orElseThrow();
        var next=new cn.rvport.backend.source.baseline.SourceWorkspace(project,"ARCHIVE",a,a,b,revision,second,
                cn.rvport.backend.source.baseline.SourceWorkspace.State.BASELINE_PENDING,3,2,2,"private");
        UUID nextConfirmation=UUID.randomUUID();confirmations.create(nextConfirmation,next,actor,"next-key","hash","KB_STANDARD",java.util.Map.of("fixed",b),java.util.Map.of("state","READY"));
        confirmations.createChain(UUID.randomUUID(),project,nextConfirmation,actor,java.util.Map.of("fixed",b),confirmations.reportGuard(project));
        assertThat(confirmations.replay(project,actor,"next-key","hash")).containsEntry("state","READY");
        var chains=new cn.rvport.backend.source.baseline.SourceAnalysisChainRepository(dsl,mapper);
        var pending=chains.find(project,chain).orElseThrow();assertThat(pending.state()).isEqualTo(cn.rvport.backend.source.baseline.SourceAnalysisChainRepository.State.PENDING_KB);
        UUID kbTask=UUID.randomUUID();sql.update("insert into tasks(id,project_id,type,status,created_by,input_snapshot) values(?,?,'KB_SCAN','PENDING',?,'{}')",kbTask,project,actor);
        chains.queued(pending,"KB",kbTask,UUID.randomUUID(),confirmations.reportGuard(project));
        var running=chains.find(project,chain).orElseThrow();assertThat(running.version()).isEqualTo(2);assertThat(chains.steps(chain).getFirst().taskId()).isEqualTo(kbTask);
        assertThatThrownBy(()->chains.transition(pending,cn.rvport.backend.source.baseline.SourceAnalysisChainRepository.State.FAILED,"stale"))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        chains.finishStep(chain,"KB","SUCCEEDED");chains.transition(running,cn.rvport.backend.source.baseline.SourceAnalysisChainRepository.State.PENDING_REPORT,null);
        assertThat(chains.steps(chain).getFirst().status()).isEqualTo("SUCCEEDED");assertThat(chains.forReport(project,UUID.randomUUID())).isEmpty();
        assertThat(publications.findImport(project,actor,"operation")).isEmpty();sql.update("update source_repair_sessions set kind='IMPORT' where id=?",session);
        assertThat(publications.findImport(project,actor,"operation").orElseThrow().id()).isEqualTo(publication.id());
        UUID profile=UUID.randomUUID(),migrationTask=UUID.randomUUID();
        sql.update("insert into model_profiles(id,name,model_provider_type,wire_api,owner_user_id) values(?,?,'OPENAI_COMPATIBLE','CHAT',?)",
                profile,"baseline-validation-"+profile,actor);
        UUID runtime=sql.queryForObject("select id from agent_runtimes where agent_type='CODEX'",UUID.class);
        sql.update("insert into tasks(id,project_id,type,status,created_by,input_snapshot) values(?,?,'AI_MIGRATION','PENDING',?,'{}')",migrationTask,project,actor);
        var migrations=new cn.rvport.backend.ai.migration.AiMigrationRepository(dsl,mapper);
        UUID migration=migrations.createRun(project,null,revision,migrationTask,profile,runtime);
        migrations.markRunning(migration);migrations.freezeProjectedItems(migration,java.util.List.of("finding:fixed"));
        migrations.freezeProjectedItems(migration,java.util.List.of("finding:fixed"));
        assertThatThrownBy(()->migrations.freezeProjectedItems(migration,java.util.List.of("finding:changed")))
                .extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
        // 检查点仓库（沙箱批处理链）已随执行器改道移除——预算预占行为不再断言
        assertThat(migrations.findRun(migration).orElseThrow().sourceRevisionId()).isEqualTo(revision);
        assertThat(migrations.findByTaskId(migrationTask).orElseThrow().scanRunId()).isNull();
        assertThat(migrations.listRuns(project,0,10)).extracting(cn.rvport.backend.ai.migration.AiMigrationRunView::id).contains(migration);
        UUID aiSession=UUID.randomUUID(),aiOperation=UUID.randomUUID();
        sql.update("""
                insert into source_repair_sessions(id,project_id,actor_id,task_id,attempt_id,kind,expected_head,expected_version,
                    lease_generation,status,expires_at,candidate_path) values(?,?,?,?,?,'AI_REPAIR',?,3,3,'PUBLISHED',now(),'private')
                """,aiSession,project,actor,migrationTask,UUID.randomUUID(),b);
        var aiOp=new cn.rvport.backend.source.baseline.SourcePublicationRepository.Operation(aiOperation,project,aiSession,"ai-result","ai-hash",
                cn.rvport.backend.source.baseline.SourcePublicationRepository.State.PREPARING,org.jooq.JSONB.valueOf("{}"),null,null);
        publications.begin(aiOp);publications.transition(aiOp,cn.rvport.backend.source.baseline.SourcePublicationRepository.State.COMPLETED,
                org.jooq.JSONB.valueOf(mapper.writeValueAsString(java.util.Map.of("commit",b,"sourceRevisionId",second))),null);
        var mappings=new cn.rvport.backend.source.baseline.SourceMigrationPublicationRepository(dsl);
        var mapped=mappings.register(project,migration,aiOperation,b,b,"c".repeat(40),"d".repeat(40),b,1);
        assertThat(mapped.resultVersion()).isEqualTo(1);assertThat(mapped.projectResultCommit()).isEqualTo(b);
        assertThat(mappings.latest(project,migration)).contains(mapped);assertThat(mappings.history(project,migration)).containsExactly(mapped);
        assertThat(mappings.register(project,migration,aiOperation,b,b,"c".repeat(40),"d".repeat(40),b,1)).isEqualTo(mapped);
        assertThatThrownBy(()->mappings.register(UUID.randomUUID(),migration,aiOperation,b,b,"c".repeat(40),"d".repeat(40),b,1))
                .extracting("code").isEqualTo("SOURCE_MIGRATION_PUBLICATION_INVALID");
        sql.update("update source_repair_sessions set status='ABORTED' where project_id=? and status='ACTIVE'",project);
        sql.update("update source_repair_sessions set status='ACTIVE' where id=?",aiSession);
        var validated=new cn.rvport.backend.source.baseline.SourceAiResultRepository(dsl);
        var checkpoint=new cn.rvport.backend.source.baseline.SourceAiResultRepository.Result(migration,migrationTask,project,actor,"input",aiSession,
                b,b,b,"c".repeat(40),"d".repeat(40),"private-payload","payload-hash",null);
        validated.insert(checkpoint);assertThat(validated.find(project,migrationTask)).contains(checkpoint);
        assertThat(validated.find(UUID.randomUUID(),migrationTask)).isEmpty();
        assertThatThrownBy(()->validated.insert(checkpoint)).extracting("code").isEqualTo("SOURCE_MIGRATION_PUBLICATION_INVALID");
        validated.rebind(checkpoint,aiSession);
        var published=java.util.Map.<String,Object>of("status","PUBLISHED","commit",b,"operationId",aiOperation.toString());
        validated.complete(checkpoint,org.jooq.JSONB.valueOf(mapper.writeValueAsString(published)));
        assertThatThrownBy(()->validated.rebind(checkpoint,aiSession)).extracting("code").isEqualTo("SOURCE_WORKSPACE_CHANGED");
        assertThatThrownBy(()->validated.complete(checkpoint,org.jooq.JSONB.valueOf("{}"))).extracting("code").isEqualTo("SOURCE_WORKSPACE_CHANGED");
        UUID reportTask=UUID.randomUUID(),report=UUID.randomUUID();
        sql.update("insert into tasks(id,project_id,type,status,created_by,input_snapshot) values(?,?,'REPORT_GENERATE','RUNNING',?,'{}')",reportTask,project,actor);
        var reviews=new cn.rvport.backend.report.review.ReviewWorkspaceRepository(dsl,mapper);
        new cn.rvport.backend.report.ReportRepository(dsl,mapper).createEvaluation(report,project,revision,reportTask,"fixture",actor);
        var selection=new cn.rvport.backend.report.review.ReportInputSelectionPolicy.Selection(project,revision,"ctx",java.util.List.of());
        var manifest=new cn.rvport.backend.report.review.ReportReviewManifest(project,revision,"ctx",cn.rvport.backend.report.review.ReportMode.STANDARD,
                selection,new cn.rvport.backend.report.review.ReportSourceSnapshotService.Manifest(revision,"digest",java.util.List.of(),null),java.util.List.of(),null,null);
        reviews.createRun(report,manifest,actor,null);reviews.initializeDraft(report,true,java.util.List.of(),java.util.List.of());
        sql.update("update ai_migration_runs set report_id=?,status='SUCCEEDED' where id=?",report,migration);
        var writer=new cn.rvport.backend.ai.migration.MigrationStatusWriter(dsl,mapper);
        writer.stage(report,migration,1,published,revision,java.util.List.of());
        var reportSources=new cn.rvport.backend.report.review.ReportSourceRepository(dsl,reviews);
        assertThat(writer.pending()).extracting(cn.rvport.backend.ai.migration.MigrationStatusWriter.Pending::runId).contains(migration);
        writer.diagnostic(new cn.rvport.backend.ai.migration.MigrationStatusWriter.Pending(report,migration,1));
        assertThat(reportSources.migration(project,revision)).isEmpty();
        transaction.executeWithoutResult(status->writer.apply(report,migration,1));
        assertThat(reviews.draft(report).orElseThrow().migrationProjectionVersion()).isEqualTo(1);
        writer.apply(report,migration,1);assertThat(reviews.draft(report).orElseThrow().migrationProjectionVersion()).isEqualTo(1);
        assertThat(reportSources.migration(project,revision)).isPresent();assertThat(reportSources.migration(project,second)).isPresent();
        writer.stage(report,migration,1,published,revision,java.util.List.of());
        assertThatThrownBy(()->writer.stage(report,migration,1,published,second,java.util.List.of())).hasMessage("MIGRATION_PROJECTION_CONFLICT");
        var rollbacks=new cn.rvport.backend.ai.migration.MigrationRollbackRepository(dsl);
        assertThatThrownBy(()->rollbacks.requireTerminal(migration)).extracting("code").isEqualTo("AI_MIGRATION_RUN_ACTIVE");
        sql.update("update tasks set status='SUCCEEDED' where id=?",migrationTask);
        rollbacks.requireTerminal(migration);validated.requireNoRollback(migrationTask);
        assertThat(rollbacks.nextVersion(migration)).isEqualTo(2);
        var rollback=new cn.rvport.backend.ai.migration.MigrationRollbackRepository.Operation(UUID.randomUUID(),migration,project,actor,aiSession,
                "rollback-key","hash","hard","c".repeat(40),"d".repeat(40),null,2,1,"PREPARING",null,null,null);
        rollbacks.insert(rollback);assertThat(rollbacks.find(migration,actor,"rollback-key")).contains(rollback);
        assertThat(rollbacks.active(migration)).isTrue();assertThat(rollbacks.pending()).extracting(cn.rvport.backend.ai.migration.MigrationRollbackRepository.Operation::id).contains(rollback.id());
        assertThatThrownBy(()->validated.requireNoRollback(migrationTask)).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
        rollbacks.prepared(rollback,"e".repeat(40));var prepared=rollbacks.get(rollback.id());assertThat(prepared.state()).isEqualTo("PREPARED");
        assertThatThrownBy(()->rollbacks.prepared(rollback,"f".repeat(40))).extracting("code").isEqualTo("SOURCE_WORKSPACE_CHANGED");
        rollbacks.diagnostic(rollback.id(),"RECOVERY_REQUIRED");assertThat(rollbacks.get(rollback.id()).reason()).isEqualTo("RECOVERY_REQUIRED");
        rollbacks.published(prepared,null,1);var rolled=rollbacks.get(rollback.id());
        rollbacks.complete(rolled,org.jooq.JSONB.valueOf("{\"state\":\"COMPLETED\"}"),org.jooq.JSONB.valueOf("{\"runViewVersion\":2}"));
        assertThat(rollbacks.get(rollback.id()).state()).isEqualTo("COMPLETED");assertThat(rollbacks.active(migration)).isFalse();
        assertThat(migrations.findRun(migration).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(rollbacks.nextVersion(migration)).isEqualTo(3);
        sql.update("update report_review_runs set publish_state='CURRENT' where report_id=?",report);
        var identity=new cn.rvport.backend.ai.migration.AiMigrationInput(project,migration,null,revision,report,"ctx",null,
                java.util.Map.of("reportReviewRevision",reviews.draft(report).orElseThrow().reviewRevision(),"reportMigrationProjectionVersion",1));
        validated.requireReportIdentity(identity);
        assertThatThrownBy(()->validated.requireReportIdentity(new cn.rvport.backend.ai.migration.AiMigrationInput(project,migration,null,revision,report,"ctx",null,java.util.Map.of())))
                .extracting("code").isEqualTo("AI_MIGRATION_REPORT_STALE");
        sql.update("update tasks set status='FAILED' where id=?",migrationTask);sql.update("update ai_migration_runs set status='FAILED' where id=?",migration);
        assertThat(writer.failedRuns()).contains(migration);writer.applyFailure(migration);writer.applyFailure(migration);
        assertThat(writer.failedRuns()).doesNotContain(migration);assertThat(reviews.draft(report).orElseThrow().migrationProjectionVersion()).isEqualTo(1);
        UUID retryTask=UUID.randomUUID();
        sql.update("insert into tasks(id,project_id,type,status,created_by,input_snapshot) values(?,?,'AI_MIGRATION','RUNNING',?,'{}')",retryTask,project,actor);
        UUID failed=migrations.createRun(project,null,revision,retryTask,profile,runtime);
        migrations.markRunning(failed);migrations.freezeProjectedItems(failed,java.util.List.of("finding:fixed"));
        sql.update("update ai_migration_runs set report_id=?,status='TIMEOUT' where id=?",report,failed);
        var candidate=new java.util.LinkedHashMap<String,Object>();
        candidate.put("sourceType","KB_FINDING");candidate.put("sourceRunId",UUID.randomUUID());candidate.put("sourceRefId",UUID.randomUUID());
        candidate.put("filePath","src/fixed.c");candidate.put("lineStart",1);candidate.put("lineEnd",1);candidate.put("severity","HIGH");
        candidate.put("title","失败投影夹具");candidate.put("fingerprint","fixed");candidate.put("evidence",java.util.Map.of("scannerFindingId","finding:fixed"));
        var failedSelection=new cn.rvport.backend.report.review.ReportInputSelectionPolicy.Selection(project,revision,"ctx",java.util.List.of(
                new cn.rvport.backend.report.review.ReportInputSelectionPolicy.Source("KB_FINDING",UUID.randomUUID(),"SUCCEEDED","v1",null,
                    java.util.Map.of(),java.util.List.of(candidate),java.util.List.of(candidate))));
        var items=new cn.rvport.backend.report.review.ReviewSnapshotFactory(mapper).create(failedSelection,manifest.source(),actor,null,java.util.List.of());
        // 上述空草稿完成仓储验证后，构造有条目的独立失败投影夹具。
        sql.update("delete from report_review_drafts where report_id=?",report);
        reviews.initializeDraft(report,true,items,java.util.List.of());
        sql.update("update report_review_items set original_snapshot=original_snapshot || ?::jsonb where report_id=?",
                mapper.writeValueAsString(java.util.Map.of("migrationState","MIGRATED","migrationRunId",migration.toString(),
                    "migrationPublicationOperationId","old-op","migrationResultCommit","old-commit","migrationInputSourceRevisionId",revision.toString())),report);
        writer.applyFailure(failed); // 自动重试尚未终止，不能写失败投影。
        assertThat(sql.queryForObject("select original_snapshot->>'migrationState' from report_review_items where report_id=?",String.class,report)).isEqualTo("MIGRATED");
        sql.update("update tasks set status='TIMEOUT' where id=?",retryTask);rollbacks.requireTerminal(failed);
        transaction.executeWithoutResult(status->writer.applyFailure(failed));
        var snapshot=mapper.readTree(sql.queryForObject("select original_snapshot::text from report_review_items where report_id=?",String.class,report));
        assertThat(snapshot.path("migrationState").asText()).isEqualTo("MIGRATION_FAILED");
        assertThat(snapshot.path("migrationRunId").asText()).isEqualTo(failed.toString());
        assertThat(snapshot.has("migrationPublicationOperationId")).isFalse();assertThat(snapshot.has("migrationResultCommit")).isFalse();
        assertThat(snapshot.has("migrationInputSourceRevisionId")).isFalse();
        long finalVersion=reviews.draft(report).orElseThrow().migrationProjectionVersion();writer.applyFailure(failed);
        assertThat(reviews.draft(report).orElseThrow().migrationProjectionVersion()).isEqualTo(finalVersion);
    }
    private void insertSession(JdbcTemplate sql,UUID id,UUID project,UUID actor,String head) {
        sql.update("""
                insert into source_repair_sessions(id,project_id,actor_id,kind,expected_head,expected_version,lease_generation,
                    status,expires_at,candidate_path) values(?,?,?,'MANUAL_REPAIR',?,2,1,'ACTIVE',now()+interval '5 minutes','private')
                """,id,project,actor,head);
    }
}
