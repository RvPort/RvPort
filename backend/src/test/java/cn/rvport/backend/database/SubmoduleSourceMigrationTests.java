package cn.rvport.backend.database;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.source.*;
import cn.rvport.backend.source.submodule.*;
import cn.rvport.backend.source.baseline.*;
import cn.rvport.backend.config.RvPortProperties;
import cn.rvport.backend.project.*;
import cn.rvport.backend.optimization.OptimizationCycleService;
import cn.rvport.backend.task.TaskEventService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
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

/** 仅连接显式启用的独立 PostgreSQL；每个用例创建并删除自己的数据库。 */
@EnabledIfEnvironmentVariable(named="RVPORT_SUBMODULE_DB_TEST",matches="true")
class SubmoduleSourceMigrationTests {
    @TempDir Path root;
    String database;DriverManagerDataSource ds;JdbcTemplate db;UUID actor,project;
    SourceRepository sources;GitOriginRepository origins;SourceWorkspaceRepository workspaces;
    SourceImportService imports;SourceLeaseService leases;SourcePublicationService publisher;
    SourceWorkspaceEvents events;TransactionTemplate tx;
    ManagedGitProcess process=new ManagedGitProcess();ManagedSourceGit git=spy(new ManagedSourceGit(process));
    SubmoduleTree trees=new SubmoduleTree(process,git);
    DriverManagerDataSource source(String url){return new DriverManagerDataSource(url,System.getenv("RVPORT_MIGRATION_TEST_USERNAME"),System.getenv("RVPORT_MIGRATION_TEST_PASSWORD"));}
    void migrate(String path)throws Exception {var l=new SpringLiquibase();l.setDataSource(ds);l.setChangeLog(path);l.afterPropertiesSet();}
    @BeforeEach void setup()throws Exception {
        String url=System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL");database="submodule_"+UUID.randomUUID().toString().replace("-","");
        new JdbcTemplate(source(url)).execute("create database "+database);ds=source(url.substring(0,url.lastIndexOf('/')+1)+database);db=new JdbcTemplate(ds);
        String master=new ClassPathResource("db/changelog/db.changelog-master.yaml").getContentAsString(StandardCharsets.UTF_8);
        int start=master.indexOf("      file: changes/0146-source-git-origins.sql");assertThat(start).isPositive();
        String previous=master.substring(0,master.lastIndexOf("  - include:",start)).replace("file: changes/","file: classpath:db/changelog/changes/")
                .replace("relativeToChangelogFile: true","relativeToChangelogFile: false");
        Path old=root.resolve("previous.yaml");Files.writeString(old,previous);migrate(old.toUri().toString());
        actor=db.queryForObject("select id from users where username='admin'",UUID.class);project=UUID.randomUUID();
        db.update("insert into projects(id,name,stage,status,created_by) values(?,'submodule fixture','PROJECT_CREATED','ACTIVE',?)",project,actor);
        migrate("classpath:db/changelog/db.changelog-master.yaml");migrate("classpath:db/changelog/db.changelog-master.yaml");
        var dsl=DSL.using(new TransactionAwareDataSourceProxy(ds),org.jooq.SQLDialect.POSTGRES);
        var manager=new DataSourceTransactionManager(ds);tx=new TransactionTemplate(manager);
        sources=new SourceRepository(dsl);origins=new GitOriginRepository(dsl);workspaces=new SourceWorkspaceRepository(dsl);
        var sessions=new SourceRepairRepository(dsl);var operations=new SourcePublicationRepository(dsl);events=mock(SourceWorkspaceEvents.class);
        leases=new SourceLeaseService(workspaces,sessions,git,manager,events);
        publisher=new SourcePublicationService(workspaces,sessions,operations,sources,git,new ObjectMapper().findAndRegisterModules(),manager,events);
        imports=new SourceImportService(workspaces,sources,new SourceOperationRepository(dsl,new ObjectMapper()),operations,publisher,leases,git,
                mock(ProjectRepository.class),mock(OptimizationCycleService.class),events,mock(TaskEventService.class),
                new RvPortProperties(new RvPortProperties.Runtime(null,null,null,root.resolve("sources").toString()),null,null),manager);
    }
    @AfterEach void cleanup(){if(database!=null)new JdbcTemplate(source(System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL"))).execute("drop database "+database+" with (force)");}
    UUID task(){UUID id=UUID.randomUUID();db.update("insert into tasks(id,project_id,type,status,input_snapshot,created_by) values(?,?,'SOURCE_GIT_SYNC','RUNNING','{}',?)",id,project,actor);return id;}
    UUID input(UUID task){UUID id=UUID.randomUUID();db.update("insert into source_imports(id,project_id,task_id,input_type,status) values(?,?,?,'GIT','RUNNING')",id,project,task);return id;}
    GitOrigin origin(UUID id,String upstream,String commit,String tree){
        origins.pin(project,db.queryForObject("select task_id from source_imports where id=?",UUID.class,id),id,"https://example.org/root",upstream);
        return new GitOrigin(id,"flatten-v1","https://example.org/root","dev",upstream,commit,tree,null,List.of());
    }
    SourceRevisionView view(Path repo,String commit,GitOrigin origin){return new SourceRevisionView(UUID.randomUUID(),project,SourceRevisionType.GIT,"fixture","https://example.org/root","https://example.org/root","dev",commit,null,repo.toString(),null,false,actor,OffsetDateTime.now(),origin);}

    @Test void upgradedSchemaPreservesLegacyAndEnforcesImmutableProjectScopedFacts()throws Exception {
        UUID old=UUID.randomUUID();sources.createGit(old,project,"legacy","https://example.org/root","dev","a".repeat(40),"unused",null,false,actor);
        assertThat(sources.findById(old).orElseThrow().gitOrigin()).isNull();
        UUID task=task(),id=input(task);String commit="a".repeat(40);
        assertThat(origins.pin(project,task,id,"https://example.org/root",commit)).isEqualTo(commit);
        assertThat(origins.pin(project,task,id,"https://example.org/root",commit)).isEqualTo(commit);
        assertThatThrownBy(()->origins.pin(project,task,id,"https://example.org/root","b".repeat(40))).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
        assertThatThrownBy(()->origins.pinned(UUID.randomUUID(),task,id,"https://example.org/root")).isInstanceOf(RuntimeException.class);
        var fact=origin(id,commit,commit,"b".repeat(40));tx.executeWithoutResult(s->origins.attach(project,old,fact));
        assertThat(sources.list(project,null,null,1,50).getFirst().gitOrigin()).isEqualTo(fact);
        assertThat(SourceRevisionResponse.from(sources.findById(old).orElseThrow()).gitOrigin()).isEqualTo(fact);
        assertThatThrownBy(()->db.update("update source_git_fetch_checkpoints set upstream_commit=? where import_id=?","b".repeat(40),id)).hasMessageContaining("immutable");
        assertThatThrownBy(()->db.update("update source_git_import_manifests set payload='{}' where id=?",id)).hasMessageContaining("immutable");
        UUID failed=input(task());
        assertThatThrownBy(()->tx.executeWithoutResult(s->{origins.pin(project,db.queryForObject("select task_id from source_imports where id=?",UUID.class,failed),failed,"https://example.org/root",commit);throw new IllegalStateException("rollback");})).hasMessage("rollback");
        assertThat(db.queryForObject("select count(*) from source_git_fetch_checkpoints where import_id=?",Integer.class,failed)).isZero();
    }

    @Test void actualImportDedupeSyncRepairRecoveryAndHistoricalSourceRemainConsistent()throws Exception {
        Path repo=root.resolve("remote.git"),files=Files.createDirectories(root.resolve("upstream/vendor"));git.initialize(repo);
        Files.writeString(files.resolve("dep.h"),"DEPENDENCY_BEFORE\n");Files.writeString(files.getParent().resolve("main.c"),"MAIN_BEFORE\n");
        var upstream=git.prepare(repo,files.getParent(),null,"upstream");UUID importId=input(task());
        String b=trees.commit(repo,upstream.tree(),upstream.commit(),importId.toString());var fact=origin(importId,upstream.commit(),b,upstream.tree());
        var first=imports.publish(view(repo,b,fact),importId,new SourceImportService.Expected(null,null),null);
        var w=workspaces.find(project).orElseThrow();
        assertThat(w.initialCommit()).isEqualTo(b);assertThat(w.headCommit()).isEqualTo(b);assertThat(w.baselineCommit()).isEqualTo(b);
        assertThat(first.gitOrigin()).isEqualTo(fact);assertThat(sources.findActive(project).orElseThrow().id()).isEqualTo(first.id());
        assertThat(imports.replay(project,actor,importId,null).id()).isEqualTo(first.id());
        UUID duplicate=input(task());
        var same=imports.publish(view(repo,b,origin(duplicate,upstream.commit(),b,upstream.tree())),duplicate,imports.preflight(project,false),null);
        assertThat(same.id()).isEqualTo(first.id());assertThat(db.queryForObject("select count(*) from source_commit_records where project_id=?",Integer.class,project)).isEqualTo(1);
        verify(events,never()).commit(any(),any(),any());
        // 上游仅身份前进，展开树相同：平台产生新提交，但不自动确认基线。
        String o2=trees.commit(repo,upstream.tree(),upstream.commit(),"upstream2");UUID secondId=input(task());
        String prepared=trees.commit(repo,upstream.tree(),o2,secondId.toString());
        var second=imports.publish(view(repo,prepared,origin(secondId,o2,prepared,upstream.tree())),secondId,imports.preflight(project,false),null);
        w=workspaces.find(project).orElseThrow();assertThat(w.baselineCommit()).isEqualTo(b);assertThat(w.headCommit()).isEqualTo(second.gitCommit());
        assertThat(w.state()).isEqualTo(SourceWorkspace.State.BASELINE_PENDING);assertThat(second.gitOrigin().importedManagedCommit()).isEqualTo(second.gitCommit());
        // 同次人工保存同时修改主文件和依赖目录，恢复只修复 ref，不重复发布。
        var lease=leases.beginManual(project,actor,w.headCommit(),w.version(),JSONB.valueOf("{}"));Path candidate=Path.of(lease.candidatePath());
        Files.writeString(candidate.resolve("main.c"),"MAIN_AFTER\n");Files.writeString(candidate.resolve("vendor/dep.h"),"DEPENDENCY_AFTER\n");
        doThrow(new IllegalStateException("fixture ref failure")).doCallRealMethod().when(git).alignHead(eq(Path.of(w.repositoryPath())),argThat(c->!c.equals(second.gitCommit())));
        assertThatThrownBy(()->publisher.publish(lease,null,candidate,"repair","repair","修复依赖","Repair dependency")).hasMessageContaining("恢复");
        var repaired=publisher.publish(lease,null,candidate,"repair","repair","修复依赖","Repair dependency");
        var c=sources.findById(UUID.fromString(repaired.get("sourceRevisionId").toString())).orElseThrow();
        assertThat(c.gitOrigin()).isEqualTo(second.gitOrigin());assertThat(c.gitCommit()).isNotEqualTo(c.gitOrigin().importedManagedCommit());
        assertThat(Files.readString(Path.of(c.workingCopyPath()).resolve("vendor/dep.h"))).isEqualTo("DEPENDENCY_AFTER\n");
        assertThat(Files.readString(Path.of(first.workingCopyPath()).resolve("vendor/dep.h"))).isEqualTo("DEPENDENCY_BEFORE\n");
        UUID forbidden=input(task());var expected=imports.preflight(project,false);
        assertThatThrownBy(()->imports.publish(view(repo,prepared,origin(forbidden,o2,prepared,upstream.tree())),forbidden,expected,null)).extracting("code").isEqualTo("SOURCE_IMPORT_DIVERGED");
        assertThat(workspaces.find(project).orElseThrow().headRevisionId()).isEqualTo(c.id());
        assertThat(db.queryForObject("select count(*) from source_git_import_manifests where project_id=?",Integer.class,project)).isEqualTo(2);
    }
}
