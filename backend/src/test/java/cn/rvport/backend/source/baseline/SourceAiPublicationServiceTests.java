package cn.rvport.backend.source.baseline;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.ai.migration.*;
import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.task.*;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.jooq.JSONB;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class SourceAiPublicationServiceTests {
    @TempDir Path root;
    UUID project=UUID.randomUUID(),task=UUID.randomUUID(),actor=UUID.randomUUID(),run=UUID.randomUUID(),revision=UUID.randomUUID(),attempt=UUID.randomUUID();
    String a="a".repeat(40),b="b".repeat(40),tree="c".repeat(40);
    SourceWorkspaceRepository workspaces=mock(SourceWorkspaceRepository.class);
    SourceRepairRepository sessions=mock(SourceRepairRepository.class);
    SourcePublicationRepository operations=mock(SourcePublicationRepository.class);
    SourceAiResultRepository results=mock(SourceAiResultRepository.class);
    SourceMigrationPublicationRepository mappings=mock(SourceMigrationPublicationRepository.class);
    SourceLeaseService leases=mock(SourceLeaseService.class);
    SourcePublicationService publications=mock(SourcePublicationService.class);
    ManagedSourceGit git=mock(ManagedSourceGit.class);
    ObjectMapper mapper=new ObjectMapper().findAndRegisterModules();
    PlatformTransactionManager manager=mock(PlatformTransactionManager.class);
    TaskExecutionContext context=mock(TaskExecutionContext.class);
    AtomicReference<SourceAiResultRepository.Result> saved=new AtomicReference<>();
    SourceAiPublicationService service;
    SourceRepairSession session;
    AiMigrationInput input;
    AiMigrationAgentRuntime.Executed executed;
    @BeforeEach void setup()throws Exception {
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(context.task()).thenReturn(new TaskView(task,project,"AI_MIGRATION",TaskStatus.RUNNING,0,null,actor,null,null,null,null,3600,null,null,0));
        when(context.attemptId()).thenReturn(attempt);
        doAnswer(call->((java.util.function.Supplier<?>)call.getArgument(0)).get()).when(context).publish(any());
        when(workspaces.find(project)).thenReturn(Optional.of(new SourceWorkspace(project,"ARCHIVE",a,a,a,revision,revision,SourceWorkspace.State.READY,1,1,0,root.resolve("project/repo.git").toString())));
        Files.createDirectories(root.resolve("project"));
        session=new SourceRepairSession(UUID.randomUUID(),project,actor,task,attempt,SourceRepairSession.Kind.AI_REPAIR,a,2,1,SourceRepairSession.Status.ACTIVE,OffsetDateTime.now().plusMinutes(15),root.resolve("candidate").toString());
        when(leases.claimTask(eq(context),eq(SourceRepairSession.Kind.AI_REPAIR),eq(a),eq(1L),any())).thenReturn(session);
        when(sessions.find(eq(project),any())).thenReturn(Optional.of(session));
        when(results.find(project,task)).thenAnswer(call->Optional.ofNullable(saved.get()));
        doAnswer(call->{saved.set(call.getArgument(0));return null;}).when(results).insert(any());
        doAnswer(call->{var old=saved.get();saved.set(new SourceAiResultRepository.Result(old.runId(),old.taskId(),old.projectId(),old.actorId(),old.inputHash(),old.sessionId(),old.projectBaseCommit(),old.snapshotCommit(),old.sourceTreeHash(),old.runBaseCommit(),old.runResultCommit(),old.payloadPath(),old.payloadSha256(),call.getArgument(1)));return null;}).when(results).complete(any(),any());
        input=new AiMigrationInput(project,run,null,revision,null,Map.of());
        Path runRepository=root.resolve("runs").resolve(run.toString()).resolve(".git");
        var output=new AiMigrationResultValidator.Result(1,List.of(new AiMigrationResultValidator.Entry("x","DONE","修复",List.of("a.c"),null)),List.of(),List.of(),0,1,0,0);
        executed=new AiMigrationAgentRuntime.Executed(output,new byte[]{1},new byte[]{2},new byte[]{3},new AiMigrationAgentRuntime.RunSource(runRepository.toString(),a,b));
        when(git.runSourceTree(runRepository,b)).thenReturn(tree);
        when(git.prepare(any(),any(),eq(a),any())).thenReturn(new ManagedSourceGit.Prepared(b,tree,true));
        when(git.tree(any(),eq(b))).thenReturn(tree);
        service=new SourceAiPublicationService(workspaces,sessions,operations,results,mappings,leases,publications,git,mapper,
                AiMigrationExecutorProperties.forMode("process",root.toString(),root.toString()),manager);
    }
    @Test void validatedBytesAndPrivateSourceSurviveRetryWithoutExecution()throws Exception {
        assertThat(service.resume(input,context)).isEmpty();
        assertThat(service.begin(input,context)).isEqualTo(session);
        service.checkpoint(input,context,session,executed);
        assertThat(saved.get().sourceTreeHash()).isEqualTo(tree);
        var resumed=service.resume(input,context).orElseThrow();
        assertThat(resumed.result()).isEqualTo(executed.result());assertThat(resumed.diffPatch()).containsExactly(1);
        verify(git).materialize(eq(root.resolve("runs").resolve(run.toString()).resolve(".git")),eq(tree),any());
        assertThat(Path.of(saved.get().payloadPath())).startsWith(root.resolve("project/validated-results"));
        var response=Map.<String,Object>of("status","PUBLISHED","commit",b,"operationId",UUID.randomUUID().toString());
        when(publications.publish(eq(session),eq(context),any(),any(),any(),any(),any())).thenReturn(response);
        assertThat(service.publish(input,context)).isEqualTo(response);
        verify(mappings).register(eq(project),eq(run),any(),eq(a),eq(b),eq(a),eq(b),eq(tree),eq(1L));
        clearInvocations(publications,git,mappings);
        assertThat(service.publish(input,context)).isEqualTo(response);verifyNoInteractions(publications,git,mappings);
        assertThatThrownBy(()->service.checkpoint(input,context,session,executed)).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
    }
    @Test void noChangesCompletesWithoutProjectPublicationMapping()throws Exception {
        service.checkpoint(input,context,session,executed);
        when(publications.publish(any(),eq(context),any(),any(),any(),any(),any())).thenReturn(Map.of("status","NO_CHANGES","commit",a));
        assertThat(service.publish(input,context)).containsEntry("status","NO_CHANGES");verifyNoInteractions(mappings);
    }
    @Test void resumeRejectsLinkToIdenticalCheckpointDirectory() throws Exception {
        service.checkpoint(input,context,session,executed);
        Path dir=Path.of(saved.get().payloadPath()).getParent();
        Path elsewhere=Files.move(dir,root.resolve("other"));
        Files.createSymbolicLink(dir,elsewhere);
        assertThatThrownBy(()->service.resume(input,context)).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        assertThat(Files.isRegularFile(Path.of(saved.get().payloadPath()))).isTrue();
    }
    @Test void tamperingAndAnotherFrozenInputCannotResume()throws Exception {
        service.checkpoint(input,context,session,executed);
        assertThatThrownBy(()->service.resume(new AiMigrationInput(project,run,null,UUID.randomUUID(),null,Map.of()),context)).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        Files.writeString(Path.of(saved.get().payloadPath()),"tampered");
        assertThatThrownBy(()->service.resume(input,context)).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
    }
    @Test void invalidRunLocationAndFailedValidationNeverCheckpoint() {
        assertThatThrownBy(()->service.checkpoint(input,context,session,new AiMigrationAgentRuntime.Executed(executed.result(),new byte[0]))).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        var wrong=new AiMigrationAgentRuntime.Executed(executed.result(),new byte[0],null,null,new AiMigrationAgentRuntime.RunSource(root.resolve("foreign/.git").toString(),a,b));
        assertThatThrownBy(()->service.checkpoint(input,context,session,wrong)).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        verify(results,never()).insert(any());
    }
    @Test void changedSourceTreeAndLostAttemptDoNotRegisterValidatedResults()throws Exception {
        when(git.prepare(any(),any(),any(),any())).thenReturn(new ManagedSourceGit.Prepared(b,a,true));
        assertThatThrownBy(()->service.checkpoint(input,context,session,executed)).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        verify(results,never()).insert(any());
        when(git.prepare(any(),any(),any(),any())).thenReturn(new ManagedSourceGit.Prepared(b,tree,true));
        doThrow(new cn.rvport.backend.worker.TaskAttemptLostException()).when(context).publish(any());
        assertThatThrownBy(()->service.checkpoint(input,context,session,executed)).isInstanceOf(cn.rvport.backend.worker.TaskAttemptLostException.class);
        try(var files=Files.list(root.resolve("project/validated-results"))) {assertThat(files.count()).isZero();}
    }
    @Test void registeredPublicationRecoveryOnlyRepairsRefsAndMapping()throws Exception {
        service.checkpoint(input,context,session,executed);
        var json=JSONB.valueOf(mapper.writeValueAsString(Map.of("status","PUBLISHED","commit",b,"operationId",UUID.randomUUID().toString())));
        var op=new SourcePublicationRepository.Operation(UUID.randomUUID(),project,session.id(),"key","hash",SourcePublicationRepository.State.REGISTERED,JSONB.valueOf("{}"),json,null);
        when(operations.find(project,session.id(),"ai:"+run)).thenReturn(Optional.of(op));
        when(operations.find(project,op.id())).thenReturn(Optional.of(op));
        clearInvocations(git);
        assertThat(service.publish(input,context)).containsEntry("commit",b);
        verify(publications).recover(op);verify(publications,never()).publish(any(),any(),any(),any(),any(),any(),any());verifyNoInteractions(git);
    }
    @Test void abortOnlyTouchesOwnActiveSession() {
        service.abort(session,context);verifyNoInteractions(leases);
        when(sessions.active(project)).thenReturn(Optional.of(session));service.abort(session,context);verify(leases).abort(session,context);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"generation","version","head","status","operation","session","release"})
    void previousAttemptCannotReleaseAChangedOrUnownedLease(String fault)throws Exception {
        recoveringWorkspace();
        var old=new SourceRepairSession(session.id(),project,actor,task,UUID.randomUUID(),session.kind(),
                fault.equals("head")?b:a,fault.equals("version")?3:2,fault.equals("generation")?2:1,
                fault.equals("status")?SourceRepairSession.Status.PUBLISHED:SourceRepairSession.Status.PUBLISHING,
                session.expiresAt(),session.candidatePath());
        when(sessions.active(project)).thenReturn(Optional.of(old));
        when(sessions.transition(old,SourceRepairSession.Status.ABORTED)).thenReturn(!fault.equals("session"));
        when(workspaces.releaseLease(any())).thenReturn(!fault.equals("release"));
        if(fault.equals("operation")) {
            var operation=new SourcePublicationRepository.Operation(UUID.randomUUID(),project,old.id(),"ai:"+run,"hash",
                    SourcePublicationRepository.State.PREPARING,JSONB.valueOf("{}"),null,null);
            when(operations.find(project,old.id(),"ai:"+run)).thenReturn(Optional.of(operation));
        }
        assertThatThrownBy(()->service.begin(input,context)).extracting("code").isEqualTo("SOURCE_MIGRATION_PUBLICATION_INVALID");
        verifyNoInteractions(leases);verify(results,never()).rebind(any(),any());
    }
    @Test void newAttemptAbortsOnlyItsOwnUnpublishedOperationAndRebindsVerifiedResult()throws Exception {
        service.checkpoint(input,context,session,executed);
        recoveringWorkspace();
        var old=new SourceRepairSession(session.id(),project,actor,task,UUID.randomUUID(),session.kind(),a,2,1,
                SourceRepairSession.Status.PUBLISHING,session.expiresAt(),session.candidatePath());
        when(sessions.active(project)).thenReturn(Optional.of(old));
        var op=new SourcePublicationRepository.Operation(UUID.randomUUID(),project,old.id(),"ai:"+run,"hash",
                SourcePublicationRepository.State.PREPARING,JSONB.valueOf("{}"),null,null);
        when(operations.find(project,old.id(),"ai:"+run)).thenReturn(Optional.of(op));
        when(operations.transition(eq(op),eq(SourcePublicationRepository.State.ABORTED),isNull(),any())).thenReturn(true);
        when(sessions.transition(old,SourceRepairSession.Status.ABORTED)).thenReturn(true);when(workspaces.releaseLease(any())).thenReturn(true);
        assertThat(service.begin(input,context)).isEqualTo(session);verify(results).rebind(saved.get(),session.id());
        verify(results,never()).requireReportIdentity(any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"different-task","different-actor","same-attempt"})
    void beginNeverAbortsAnotherLease(String kind)throws Exception {
        recoveringWorkspace();
        var old=new SourceRepairSession(session.id(),project,kind.equals("different-actor")?UUID.randomUUID():actor,
                kind.equals("different-task")?UUID.randomUUID():task,kind.equals("same-attempt")?attempt:UUID.randomUUID(),session.kind(),a,2,1,
                SourceRepairSession.Status.ACTIVE,session.expiresAt(),session.candidatePath());
        when(sessions.active(project)).thenReturn(Optional.of(old));
        doThrow(SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED")).when(leases).claimTask(any(),any(),any(),anyLong(),any());
        assertThatThrownBy(()->service.begin(input,context)).extracting("code").isEqualTo("SOURCE_WORKSPACE_CHANGED");
        verify(sessions,never()).transition(any(),any());verify(workspaces,never()).releaseLease(any());
    }
    @Test void currentRevisionAndHeadMustStillMatchBeforeRebinding()throws Exception {
        when(workspaces.find(project)).thenReturn(Optional.of(new SourceWorkspace(project,"ARCHIVE",a,b,b,UUID.randomUUID(),UUID.randomUUID(),
                SourceWorkspace.State.READY,5,2,0,root.resolve("project/repo.git").toString())));
        assertThatThrownBy(()->service.begin(input,context)).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
        when(workspaces.find(project)).thenReturn(Optional.of(new SourceWorkspace(project,"ARCHIVE",a,a,a,revision,revision,
                SourceWorkspace.State.READY,1,1,0,root.resolve("project/repo.git").toString())));
        service.checkpoint(input,context,session,executed);
        when(workspaces.find(project)).thenReturn(Optional.of(new SourceWorkspace(project,"ARCHIVE",a,a,b,revision,UUID.randomUUID(),
                SourceWorkspace.State.BASELINE_PENDING,4,1,0,root.resolve("project/repo.git").toString())));
        assertThatThrownBy(()->service.begin(input,context)).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
        verify(results,never()).rebind(any(),any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"actor","run","outside","missing","null-result","invalid-result","all-missing"})
    void corruptedCheckpointNeverResumesAsValidatedOutput(String kind)throws Exception {
        service.checkpoint(input,context,session,executed);var old=saved.get();Path payload=Path.of(old.payloadPath());String sha=old.payloadSha256();
        if(kind.equals("null-result") || kind.equals("invalid-result") || kind.equals("all-missing")) {
            var result=kind.equals("null-result")?null:new AiMigrationResultValidator.Result(1,List.of(),kind.equals("invalid-result")?List.of("unknown"):List.of(),List.of(),
                    kind.equals("invalid-result")?1:0,0,0,0);
            Files.write(payload,mapper.writeValueAsBytes(new AiMigrationAgentRuntime.Executed(result,new byte[0])));
            sha=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(payload)));
        }
        if(kind.equals("missing"))Files.delete(payload);
        saved.set(new SourceAiResultRepository.Result(kind.equals("run")?UUID.randomUUID():run,task,project,kind.equals("actor")?UUID.randomUUID():actor,
                old.inputHash(),old.sessionId(),a,b,tree,a,b,kind.equals("outside")?root.resolve("outside.json").toString():payload.toString(),sha,null));
        assertThatThrownBy(()->service.resume(input,context)).extracting("code").isEqualTo("SOURCE_MIGRATION_PUBLICATION_INVALID");
    }
    @Test void noCheckpointAndMismatchedSnapshotCannotPublish()throws Exception {
        assertThatThrownBy(()->service.publish(input,context)).extracting("code").isEqualTo("SOURCE_MIGRATION_PUBLICATION_INVALID");
        service.checkpoint(input,context,session,executed);when(git.tree(any(),any())).thenReturn(a);
        assertThatThrownBy(()->service.publish(input,context)).extracting("code").isEqualTo("SOURCE_MIGRATION_PUBLICATION_INVALID");
        verifyNoInteractions(publications,mappings);
    }
    private void recoveringWorkspace() {
        when(workspaces.find(project)).thenReturn(Optional.of(new SourceWorkspace(project,"ARCHIVE",a,a,a,revision,revision,
                SourceWorkspace.State.EDITING,2,1,1,root.resolve("project/repo.git").toString())));
        when(leases.claimTask(eq(context),eq(SourceRepairSession.Kind.AI_REPAIR),eq(a),anyLong(),any())).thenReturn(session);
    }
}
