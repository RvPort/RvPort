package cn.rvport.backend.database;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.ai.migration.*;
import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.source.baseline.*;
import cn.rvport.backend.source.validation.*;
import cn.rvport.backend.task.*;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import liquibase.integration.spring.SpringLiquibase;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

/** 独立随机数据库，真实 PostgreSQL/Git 发布；仅任务执行围栏和事件投递使用受控夹具。 */
@EnabledIfEnvironmentVariable(named="RVPORT_VALIDATION_DB_TEST",matches="true")
class ValidationSourceMigrationTests {
    @TempDir Path root;
    String schema;
    DriverManagerDataSource dataSource;
    JdbcTemplate db;
    UUID actor,project,revision;
    private DriverManagerDataSource source(String url) {
        return new DriverManagerDataSource(url,System.getenv("RVPORT_MIGRATION_TEST_USERNAME"),System.getenv("RVPORT_MIGRATION_TEST_PASSWORD"));
    }
    private void migrate(String path) throws Exception {
        var migration=new SpringLiquibase();migration.setDataSource(dataSource);migration.setDefaultSchema("public");
        migration.setChangeLog(path);migration.afterPropertiesSet();
    }
    @BeforeEach void baseline(TestInfo testInfo) throws Exception {
        schema="validation_"+UUID.randomUUID().toString().replace("-","");
        String url=System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL");
        new JdbcTemplate(source(url)).execute("create database "+schema);
        dataSource=source(url.substring(0,url.lastIndexOf('/')+1)+schema);db=new JdbcTemplate(dataSource);
        String master=new ClassPathResource("db/changelog/db.changelog-master.yaml").getContentAsString(StandardCharsets.UTF_8);
        int start=master.indexOf("      file: changes/0144-validation-source-identity.sql");
        assertThat(start).isPositive();
        String previous=master.substring(0,master.lastIndexOf("  - include:",start))
                .replace("file: changes/","file: classpath:db/changelog/changes/").replace("relativeToChangelogFile: true","relativeToChangelogFile: false");
        if(testInfo.getTestMethod().orElseThrow().getName().equals("upgradesAlreadyAppliedLocalMigrationWithoutChangingItsIdentity")) {
            previous=previous.replaceAll("(?m)^  - include:\\r?\\n      file: classpath:db/changelog/changes/014[45]-(ai-migration-verify|verify-repair-kind)\\.sql\\r?\\n      relativeToChangelogFile: false\\r?\\n?","");
        }
        Path file=root.resolve("previous.yaml");Files.writeString(file,previous);migrate(file.toUri().toString());
        actor=db.queryForObject("select id from users where username='admin'",UUID.class);project=UUID.randomUUID();revision=UUID.randomUUID();
        db.update("insert into projects(id,name,stage,status,created_by) values(?,'validation fixture','PROJECT_CREATED','ACTIVE',?)",project,actor);
        db.update("insert into source_revisions(id,project_id,revision_type,created_by,is_active) values(?,?,'ARCHIVE',?,true)",revision,project,actor);
    }
    @AfterEach void cleanup() {
        if(schema!=null)new JdbcTemplate(source(System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL"))).execute("drop database "+schema+" with (force)");
    }
    private UUID task(String type) {
        UUID id=UUID.randomUUID();db.update("insert into tasks(id,project_id,type,status,input_snapshot,created_by) values(?,?,?,'RUNNING','{}',?)",id,project,type,actor);return id;
    }
    private void upgrade() throws Exception {migrate("classpath:db/changelog/changes/0144-validation-source-identity.sql");}

    @Test void upgradesAlreadyAppliedLocalMigrationWithoutChangingItsIdentity() throws Exception {
        assertThat(db.queryForObject("select count(*) from information_schema.tables where table_name='ai_migration_verify_runs'",Integer.class)).isZero();
        upgrade();
        String checksum=db.queryForObject("select md5sum from databasechangelog where id='0144-validation-source-identity'",String.class);
        migrate("classpath:db/changelog/db.changelog-master.yaml");
        migrate("classpath:db/changelog/db.changelog-master.yaml");
        assertThat(db.queryForObject("select md5sum from databasechangelog where id='0144-validation-source-identity'",String.class)).isEqualTo(checksum);
        assertThat(db.queryForObject("select count(*) from databasechangelog where id in ('0144-validation-source-identity','0144-ai-migration-verify-runs','0144-ai-migration-verify-checks','0145-verify-repair-kind')",Integer.class)).isEqualTo(4);
        assertThat(db.queryForObject("select count(*) from ai_migration_verify_runs",Integer.class)).isZero();
        assertThat(db.queryForObject("select count(*) from validation_build_batches",Integer.class)).isZero();
    }

    @Test void upgradesLegacyFactsWithoutInventingValidationIdentity() throws Exception {
        UUID task=task("BUILD_VALIDATION"),credential=UUID.randomUUID(),environment=UUID.randomUUID(),build=UUID.randomUUID(),deploy=UUID.randomUUID();
        db.update("insert into credentials(id,project_id,name,kind,encrypted_payload,owner_user_id,kms_key_version,status) values(?,?,'fixture','SSH_KEY',decode('01','hex'),?,'1','ACTIVE')",credential,project,actor);
        db.update("insert into environments(id,project_id,name,role,arch,host,username,credential_id,status,created_by) values(?,?,'fixture','SOURCE_X86','x86_64','unused.invalid','root',?,'UNKNOWN',?)",environment,project,credential,actor);
        db.update("insert into build_runs(id,project_id,task_id,source_revision_id,environment_id,command,status) values(?,?,?,?,?,'legacy command','SUCCEEDED')",build,project,task,revision,environment);
        db.update("insert into source_deploy_runs(id,project_id,task_id,source_revision_id,environment_id,remote_path,status) values(?,?,?,?,?,'/legacy','SUCCEEDED')",deploy,project,task,revision,environment);
        upgrade();upgrade();
        assertThat(db.queryForMap("select validation_build_run_id,validation_source_identity,remote_path from source_deploy_runs where id=?",deploy))
                .containsEntry("validation_build_run_id",null).containsEntry("validation_source_identity",null).containsEntry("remote_path","/legacy");
        assertThat(db.queryForObject("select input_snapshot::text from tasks where id=?",String.class,task)).isEqualTo("{}");
        assertThat(db.queryForObject("select count(*) from validation_build_batches",Integer.class)).isZero();
        var dsl=DSL.using(dataSource,org.jooq.SQLDialect.POSTGRES);
        var leases=new ValidationDeploymentRepository(dsl);UUID attempt=UUID.randomUUID(),newAttempt=UUID.randomUUID();
        leases.bind(deploy,build,"a".repeat(64));leases.requireBinding(deploy,build,"a".repeat(64));
        leases.acquire(build,task,attempt,120);assertThatThrownBy(()->leases.requireUnused(build)).hasMessageContaining("使用");
        assertThatThrownBy(()->leases.acquire(build,task,newAttempt,120)).hasMessageContaining("使用");
        db.update("update validation_artifact_leases set expires_at=now()-interval '1 second' where build_run_id=?",build);
        leases.acquire(build,task,newAttempt,120);leases.release(build,task,attempt);
        assertThatThrownBy(()->leases.requireUnused(build)).hasMessageContaining("使用");
        leases.release(build,task,newAttempt);leases.requireUnused(build);
        var repository=new cn.rvport.backend.source.deploy.SourceDeployRepository(dsl,new ObjectMapper());
        assertThat(repository.findLatestSucceeded(project,revision,environment,0)).isEmpty();
        assertThat(repository.findById(deploy)).isPresent();
    }

    @Test void actualAiPublicationRecoveryAndForwardRevertSelectPublishedContent() throws Exception {
        upgrade();migrate("classpath:db/changelog/changes/0146-source-git-origins.sql");var manager=new DataSourceTransactionManager(dataSource);var tx=new TransactionTemplate(manager);
        var dsl=DSL.using(new TransactionAwareDataSourceProxy(dataSource),org.jooq.SQLDialect.POSTGRES);
        var workspaces=new SourceWorkspaceRepository(dsl);var sessions=new SourceRepairRepository(dsl);
        var operations=new SourcePublicationRepository(dsl);var sources=new SourceRepository(dsl);
        var git=spy(new ManagedSourceGit(new ManagedGitProcess()));var mapper=new ObjectMapper().findAndRegisterModules();
        var events=mock(SourceWorkspaceEvents.class);var leases=new SourceLeaseService(workspaces,sessions,git,manager,events);
        var publications=new SourcePublicationService(workspaces,sessions,operations,sources,git,mapper,manager,events);
        var mappings=new SourceMigrationPublicationRepository(dsl);
        var resolver=new ValidationSourceResolver(workspaces,sources,new ValidationSourceRepository(dsl),
                new cn.rvport.backend.project.runtime.ProjectRuntimeEnvironmentRepository(dsl),new cn.rvport.backend.environment.EnvironmentRepository(dsl,mapper));
        Path candidate=Files.createDirectory(root.resolve("initial")),repository=root.resolve("project/repository.git"),fixed=root.resolve("project/revisions/initial");
        Files.writeString(candidate.resolve("main.c"),"BEFORE\n");Files.createDirectory(candidate.resolve("vendor"));Files.writeString(candidate.resolve("vendor/dep.h"),"DEPENDENCY_BEFORE\n");
        git.initialize(repository);var a=git.prepare(repository,candidate,null,"initial");
        Files.createDirectories(fixed.getParent());git.materialize(repository,a.commit(),fixed);git.alignHead(repository,a.commit());
        db.update("update source_revisions set revision_type='GIT',git_url='https://example.org/root',git_commit=?,working_copy_path=? where id=?",a.commit(),fixed.toString(),revision);
        UUID sourceImport=UUID.randomUUID(),sourceTask=task("SOURCE_GIT_SYNC");
        db.update("insert into source_imports(id,project_id,task_id,input_type,status) values(?,?,?,'GIT','SUCCEEDED')",sourceImport,project,sourceTask);
        var originRepository=new cn.rvport.backend.source.submodule.GitOriginRepository(dsl);
        var origin=new cn.rvport.backend.source.submodule.GitOrigin(sourceImport,"flatten-v1","https://example.org/root","dev",a.commit(),a.commit(),a.tree(),null,
                List.of(new cn.rvport.backend.source.submodule.GitOrigin.Module("vendor","","https://example.org/dep",a.commit())));
        tx.executeWithoutResult(s->{originRepository.pin(project,sourceTask,sourceImport,origin.repositoryUrl(),a.commit());originRepository.attach(project,revision,origin);});
        tx.executeWithoutResult(s->workspaces.initialize(new SourceWorkspace(project,"GIT",a.commit(),a.commit(),a.commit(),revision,revision,SourceWorkspace.State.READY,1,1,0,repository.toString()),a.tree(),actor,"初始","Initial"));
        var initial=resolver.current(project);assertThat(initial.canBuild()).isTrue();
        UUID task=task("AI_MIGRATION"),run=UUID.randomUUID(),report=UUID.randomUUID(),profile=UUID.randomUUID();
        UUID runtime=db.queryForObject("select id from agent_runtimes order by id limit 1",UUID.class);
        db.update("insert into model_profiles(id,owner_user_id,name,model_provider_type,wire_api) values(?,?,'fixture','OPENAI_COMPATIBLE','CHAT')",profile,actor);
        db.update("insert into reports(id,project_id,task_id,report_type,status,title,generated_by,source_revision_id) values(?,?,?,'EVALUATION','SUCCEEDED','fixture',?,?)",report,project,task("REPORT_GENERATE"),actor,revision);
        db.update("insert into report_review_runs(report_id,project_id,source_revision_id,mode,context_hash,manifest,configuration_user_id,generation_sequence,publish_state) values(?,?,?,'STANDARD','fixture','{}',?,1,'CURRENT')",report,project,revision,actor);
        db.update("insert into report_review_drafts(report_id) values(?)",report);
        db.update("insert into ai_migration_runs(id,project_id,task_id,status,model_profile_id,agent_runtime_id,source_revision_id,report_id) values(?,?,?,'RUNNING',?,?,?,?)",run,project,task,profile,runtime,revision,report);
        var context=mock(TaskExecutionContext.class);UUID attempt=UUID.randomUUID();
        when(context.task()).thenReturn(new TaskView(task,project,"AI_MIGRATION",TaskStatus.RUNNING,0,null,actor,null,null,null,null,3600,null,null,0));
        when(context.attemptId()).thenReturn(attempt);doAnswer(c->((java.util.function.Supplier<?>)c.getArgument(0)).get()).when(context).publish(any());
        var input=new AiMigrationInput(project,run,null,revision,report,"fixture",null,Map.of("reportReviewRevision",0,"reportMigrationProjectionVersion",0));
        var ai=new SourceAiPublicationService(workspaces,sessions,operations,new SourceAiResultRepository(dsl),mappings,leases,publications,git,mapper,
                AiMigrationExecutorProperties.forMode("process",root.toString(),root.toString()),manager);
        var session=ai.begin(input,context);assertThat(resolver.current(project).canBuild()).isFalse();
        Path runRepository=root.resolve("runs/"+run+"/.git"),runFiles=Files.createDirectories(root.resolve("run-files/source"));
        Files.writeString(runFiles.resolve("main.c"),"BEFORE\n");Files.createDirectory(runFiles.resolve("vendor"));Files.writeString(runFiles.resolve("vendor/dep.h"),"DEPENDENCY_BEFORE\n");
        git.initialize(runRepository);var runA=git.prepare(runRepository,runFiles.getParent(),null,"run initial");
        Files.writeString(runFiles.resolve("main.c"),"AFTER\n");Files.writeString(runFiles.resolve("vendor/dep.h"),"DEPENDENCY_AFTER\n");var runB=git.prepare(runRepository,runFiles.getParent(),runA.commit(),"run repair");
        var result=new AiMigrationResultValidator.Result(1,List.of(new AiMigrationResultValidator.Entry("fixture","DONE","修复",List.of("main.c"),null)),List.of(),List.of(),0,1,0,0);
        ai.checkpoint(input,context,session,new AiMigrationAgentRuntime.Executed(result,new byte[]{1},new byte[]{2},new byte[]{3},new AiMigrationAgentRuntime.RunSource(runRepository.toString(),runA.commit(),runB.commit())));
        // 真实登记后注入 Git ref 收尾失败，不能将不完整发布作为构建目标。
        doThrow(new IllegalStateException("fixture ref failure")).doCallRealMethod().when(git).alignHead(eq(repository),argThat(c->!c.equals(a.commit())));
        assertThatThrownBy(()->ai.publish(input,context)).hasMessageContaining("恢复");
        assertThat(workspaces.find(project).orElseThrow().state()).isEqualTo(SourceWorkspace.State.RECOVERY_REQUIRED);
        assertThat(resolver.current(project).canBuild()).isFalse();
        var published=ai.publish(input,context);UUID repaired=UUID.fromString(published.get("sourceRevisionId").toString());
        var selected=resolver.current(project);assertThat(selected.canBuild()).isTrue();assertThat(selected.baselineConfirmationRequired()).isTrue();
        assertThat(selected.source().sourceRevisionId()).isEqualTo(repaired);assertThat(selected.source().migrationRunId()).isEqualTo(run);
        assertThat(Files.readString(Path.of(sources.findById(repaired).orElseThrow().workingCopyPath()).resolve("main.c"))).isEqualTo("AFTER\n");
        assertThat(Files.readString(Path.of(sources.findById(repaired).orElseThrow().workingCopyPath()).resolve("vendor/dep.h"))).isEqualTo("DEPENDENCY_AFTER\n");
        assertThat(sources.findById(repaired).orElseThrow().gitOrigin()).isEqualTo(origin);
        assertThat(Files.readString(fixed.resolve("vendor/dep.h"))).isEqualTo("DEPENDENCY_BEFORE\n");
        assertThat(ai.publish(input,context)).isEqualTo(published);
        db.update("update tasks set status='FAILED' where id=?",task);db.update("update ai_migration_runs set status='FAILED' where id=?",run);
        assertThat(resolver.current(project).source()).isEqualTo(selected.source());
        // 运行页状态变化不发布项目源码；向前回滚必须生成另一个项目提交及正式映射。
        var w=workspaces.find(project).orElseThrow();var revert=leases.claimRevert(project,actor,w.headCommit(),w.version(),JSONB.valueOf("{\"migrationRunId\":\""+run+"\"}"));
        var reverted=publications.publish(revert,null,candidate,"revert","fixture","恢复初始内容","Restore initial content");
        assertThat(resolver.current(project).canBuild()).isFalse();
        mappings.register(project,run,UUID.fromString(reverted.get("operationId").toString()),w.headCommit(),reverted.get("commit").toString(),runB.commit(),runA.commit(),a.tree(),2);
        var rolled=resolver.current(project);assertThat(rolled.canBuild()).isTrue();
        assertThat(rolled.source().sourceIdentity()).isNotEqualTo(initial.source().sourceIdentity()).isNotEqualTo(selected.source().sourceIdentity());
        assertThat(rolled.source().treeHash()).isEqualTo(a.tree());
        // 上游 VERIFY_REPAIR 发布必须能作为未确认的新验证版本，且验证运行关联不可伪造。
        UUID verifyTask=task("AI_MIGRATION_VERIFY"),verifyRun=UUID.randomUUID();
        db.update("insert into ai_migration_verify_runs(id,project_id,task_id,migration_run_id,status) values(?,?,?,?,'SUCCEEDED')",verifyRun,project,verifyTask,run);
        var verifyWorkspace=workspaces.find(project).orElseThrow();
        var verifySession=leases.claimVerifyRepair(project,actor,verifyTask,verifyWorkspace.headCommit(),verifyWorkspace.version(),
                JSONB.valueOf("{\"verifyRunId\":\""+verifyRun+"\"}"));
        Files.writeString(candidate.resolve("main.c"),"VERIFY_FIXED\n");
        var verifyPublished=publications.publish(verifySession,null,candidate,"verify-fixed","fixture-verify","验证修复","Verification repair");
        var verified=resolver.current(project);assertThat(verified.canBuild()).isTrue();
        assertThat(verified.source().origin()).isEqualTo("VERIFY_REPAIR");
        assertThat(verified.baselineConfirmationRequired()).isTrue();
        assertThat(verified.source().sourceRevisionId()).isEqualTo(UUID.fromString(verifyPublished.get("sourceRevisionId").toString()));
        assertThat(Files.readString(Path.of(sources.findById(verified.source().sourceRevisionId()).orElseThrow().workingCopyPath()).resolve("main.c"))).isEqualTo("VERIFY_FIXED\n");
        db.update("update ai_migration_verify_runs set status='FAILED' where id=?",verifyRun);
        assertThat(resolver.current(project).canBuild()).isFalse();
        db.update("update ai_migration_verify_runs set status='SUCCEEDED',task_id=null where id=?",verifyRun);
        assertThat(resolver.current(project).canBuild()).isFalse();
        db.update("update ai_migration_verify_runs set task_id=? where id=?",verifyTask,verifyRun);
        resolver.requireUnchanged(verified.source());
        verify(events,atLeastOnce()).workspace(any(),isNull(),any(),contains("发布已完成"),any());
    }
}
