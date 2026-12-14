package cn.rvport.backend.source.baseline;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.source.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.jooq.JSONB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class SourcePublicationServiceTests {
    @TempDir Path root;
    final UUID project=UUID.randomUUID(),actor=UUID.randomUUID(),base=UUID.randomUUID(),sessionId=UUID.randomUUID();
    final String a="a".repeat(40),b="b".repeat(40),tree="c".repeat(40);
    final SourceWorkspaceRepository workspaces=mock(SourceWorkspaceRepository.class);
    final SourceRepairRepository sessions=mock(SourceRepairRepository.class);
    final SourcePublicationRepository operations=mock(SourcePublicationRepository.class);
    final SourceRepository sources=mock(SourceRepository.class);
    final ManagedSourceGit git=mock(ManagedSourceGit.class);
    final PlatformTransactionManager manager=mock(PlatformTransactionManager.class);
    final SourceWorkspaceEvents events=mock(SourceWorkspaceEvents.class);
    final AtomicReference<SourceWorkspace> workspace=new AtomicReference<>();
    final AtomicReference<SourceRepairSession> session=new AtomicReference<>();
    final AtomicReference<SourcePublicationRepository.Operation> operation=new AtomicReference<>();
    SourceRepairSession expected;
    SourcePublicationService service;
    @BeforeEach void setup() throws Exception {
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        workspace.set(new SourceWorkspace(project,"ARCHIVE",a,a,a,base,base,SourceWorkspace.State.EDITING,2,1,1,root.resolve("repo.git").toString()));
        expected=new SourceRepairSession(sessionId,project,actor,null,null,SourceRepairSession.Kind.MANUAL_REPAIR,a,2,1,
                SourceRepairSession.Status.ACTIVE,OffsetDateTime.now().plusMinutes(15),root.resolve("source").toString());session.set(expected);
        when(workspaces.find(project)).thenAnswer(call->Optional.of(workspace.get()));
        when(sessions.find(project,sessionId)).thenAnswer(call->Optional.of(session.get()));
        when(sessions.transition(any(),any())).thenAnswer(call->{var old=call.getArgument(0,SourceRepairSession.class);
            if(old.status()!=session.get().status())return false;
            session.set(new SourceRepairSession(old.id(),old.projectId(),old.actorId(),old.taskId(),old.attemptId(),old.kind(),old.expectedHead(),
                    old.expectedVersion(),old.leaseGeneration(),call.getArgument(1),old.expiresAt(),old.candidatePath()));return true;});
        when(operations.find(eq(project),eq(sessionId),anyString())).thenAnswer(call->Optional.ofNullable(operation.get()));
        when(operations.find(eq(project),any(UUID.class))).thenAnswer(call->Optional.ofNullable(operation.get()));
        doAnswer(call->{operation.set(call.getArgument(0));return null;}).when(operations).begin(any());
        when(operations.prepared(any(),any())).thenAnswer(call->{var old=operation.get();operation.set(new SourcePublicationRepository.Operation(old.id(),project,sessionId,
                old.key(),old.requestHash(),old.state(),call.getArgument(1),old.response(),old.reasonCode()));return true;});
        when(operations.transition(any(),any(),any(),any())).thenAnswer(call->{
            var old=operation.get();var expected=call.getArgument(0,SourcePublicationRepository.Operation.class);if(old.state()!=expected.state())return false;
            JSONB response=call.getArgument(2);operation.set(new SourcePublicationRepository.Operation(old.id(),project,sessionId,old.key(),old.requestHash(),
                    call.getArgument(1),old.prepared(),response==null?old.response():response,call.getArgument(3)));return true;
        });
        when(workspaces.advanceHead(any(),any(),any(),anyLong())).thenAnswer(call->{var old=workspace.get();workspace.set(copy(old,call.getArgument(1),call.getArgument(2),SourceWorkspace.State.BASELINE_PENDING));return true;});
        when(workspaces.releaseLease(any())).thenAnswer(call->{var old=workspace.get();workspace.set(copy(old,old.headCommit(),old.headRevisionId(),SourceWorkspace.State.READY));return true;});
        when(workspaces.changeState(any(),any())).thenAnswer(call->{var old=workspace.get();workspace.set(copy(old,old.headCommit(),old.headRevisionId(),call.getArgument(1)));return true;});
        when(git.prepare(any(),any(),eq(a),anyString())).thenReturn(new ManagedSourceGit.Prepared(b,tree,true));
        when(sources.findById(base)).thenReturn(Optional.of(new SourceRevisionView(base,project,SourceRevisionType.ARCHIVE,null,null,null,null,null,null,"fixed",null,true,actor,null)));
        service=new SourcePublicationService(workspaces,sessions,operations,sources,git,new ObjectMapper().findAndRegisterModules(),manager,events);
    }
    @Test void oneSingleParentCommitAdvancesOnlyHeadAndCompletedReplayDoesNoGitWork() throws Exception {
        var result=publish("hash");
        assertThat(result).containsEntry("status","PUBLISHED").containsEntry("commit",b);
        assertThat(workspace.get().baselineCommit()).isEqualTo(a);assertThat(workspace.get().headCommit()).isEqualTo(b);
        assertThat(operation.get().state()).isEqualTo(SourcePublicationRepository.State.COMPLETED);
        verify(workspaces).recordCommit(eq(project),eq(b),eq(a),eq(tree),any(),eq("MANUAL_REPAIR"),eq(actor),isNull(),eq("修复"),eq("Repair"));
        verify(sources,never()).clearActive(any());
        verify(events).commit(any(),any(),eq(a));
        clearInvocations(git,sources);
        assertThat(publish("hash")).isEqualTo(result);verifyNoInteractions(git,sources);
        assertThatThrownBy(()->publish("other")).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
    }
    @Test void expandedImportRebasesOntoManagedHeadAndRepairKeepsOriginalSourceFacts()throws Exception {
        UUID id=UUID.randomUUID();
        var fact=new cn.rvport.backend.source.submodule.GitOrigin(id,"flatten-v1","https://example.org/root","dev",a,a,tree,null,List.of());
        var previous=new SourceRevisionView(base,project,SourceRevisionType.GIT,"v1","https://example.org/root","https://example.org/root","dev",a,null,"fixed",null,true,actor,null,fact);
        when(sources.findById(base)).thenReturn(Optional.of(previous));
        var imported=previous.withGitOrigin(new cn.rvport.backend.source.submodule.GitOrigin(id,"flatten-v1","https://example.org/root","dev",b,b,tree,null,List.of()));
        expected=new SourceRepairSession(sessionId,project,actor,null,null,SourceRepairSession.Kind.IMPORT,a,2,1,SourceRepairSession.Status.ACTIVE,OffsetDateTime.now().plusMinutes(15),"candidate");session.set(expected);
        when(workspaces.commit(project,a)).thenReturn(Optional.of(new SourceWorkspaceRepository.Commit(a,null,tree,base,1,"IMPORT",actor,null,"初始","Initial")));
        when(git.importExpanded(any(),any(),any(),eq(a),any(),eq(previous),eq(true))).thenReturn(new ManagedSourceGit.Prepared(b,tree,true));
        var result=service.publish(expected,null,root.resolve("candidate"),id.toString(),"hash","导入","Import",imported);
        assertThat(result).containsEntry("commit",b);verify(git,never()).importCommit(any(),any(),any(),any());
        verify(sources).createManaged(any(),argThat(s->s.gitOrigin().importedManagedCommit().equals(b)),eq(b),any(),eq("导入"),eq(false),eq(actor));
        verify(sources).completeImport(eq(id),any());
    }
    @Test void unchangedTreeEndsSessionWithoutRevisionOrProjectCommit() throws Exception {
        when(git.prepare(any(),any(),eq(a),anyString())).thenReturn(new ManagedSourceGit.Prepared(a,tree,false));
        assertThat(publish("hash")).containsEntry("status","NO_CHANGES").containsEntry("commit",a);
        assertThat(session.get().status()).isEqualTo(SourceRepairSession.Status.PUBLISHED);
        assertThat(workspace.get().state()).isEqualTo(SourceWorkspace.State.READY);
        assertThat(workspace.get().hasPendingBaseline()).isFalse();
        assertThat(workspace.get().canConfirm()).isFalse();
        verify(workspaces,never()).recordCommit(any(),any(),any(),any(),any(),any(),any(),any(),any(),any());
        verify(git,never()).materialize(any(),any(),any());verifyNoInteractions(sources);
        verify(events,never()).commit(any(),any(),any());
    }
    @Test void materializationFailureAbortsBeforeRegistrationAndKeepsBaselineAndHead() throws Exception {
        doThrow(new IOException("missing-object")).when(git).materialize(any(),any(),any());
        assertThatThrownBy(()->publish("hash")).hasMessage("missing-object");
        assertThat(operation.get().state()).isEqualTo(SourcePublicationRepository.State.ABORTED);
        assertThat(session.get().status()).isEqualTo(SourceRepairSession.Status.ABORTED);
        assertThat(workspace.get().headCommit()).isEqualTo(a);verifyNoInteractions(sources);
        assertThat(workspace.get().hasPendingBaseline()).isFalse();
        assertThat(workspace.get().canConfirm()).isFalse();
        verify(events,never()).commit(any(),any(),any());
        assertThatThrownBy(()->publish("hash")).hasMessageContaining("失效");
    }
    @Test void refFailureRetainsRegisteredCommitAndRetryOnlyRepairsIndex() throws Exception {
        doThrow(new IllegalStateException("disk")).when(git).alignHead(any(),any());
        assertThatThrownBy(()->publish("hash")).hasMessageContaining("恢复");
        assertThat(workspace.get().headCommit()).isEqualTo(b);assertThat(workspace.get().state()).isEqualTo(SourceWorkspace.State.RECOVERY_REQUIRED);
        assertThat(workspace.get().hasPendingBaseline()).isTrue();
        assertThat(workspace.get().canConfirm()).isFalse();
        assertThat(operation.get().state()).isEqualTo(SourcePublicationRepository.State.RECOVERY_REQUIRED);
        doNothing().when(git).alignHead(any(),any());clearInvocations(git,sources);
        assertThat(publish("hash")).containsEntry("commit",b);
        verify(git,never()).prepare(any(),any(),any(),any());verifyNoInteractions(sources);
        assertThat(workspace.get().state()).isEqualTo(SourceWorkspace.State.BASELINE_PENDING);
        assertThat(workspace.get().canConfirm()).isTrue();
        verify(events,times(1)).commit(any(),any(),eq(a));
    }
    @Test void backgroundRecoveryValidatesRegisteredCommitAndDoesNotRepeatSourcePreparation() throws Exception {
        doThrow(new IllegalStateException("disk")).when(git).alignHead(any(),any());
        assertThatThrownBy(()->publish("hash")).hasMessageContaining("恢复");
        var prepared=new ObjectMapper().readTree(operation.get().prepared().data());
        when(workspaces.commit(project,b)).thenReturn(Optional.of(new SourceWorkspaceRepository.Commit(b,a,tree,
                UUID.fromString(prepared.path("revisionId").asText()),2,"MANUAL_REPAIR",actor,null,"修复","Repair")));
        doNothing().when(git).alignHead(any(),any());clearInvocations(git);
        service.recover(operation.get());assertThat(operation.get().state()).isEqualTo(SourcePublicationRepository.State.COMPLETED);
        verify(git,never()).prepare(any(),any(),any(),any());verify(git).alignHead(root.resolve("repo.git"),b);
        clearInvocations(git);service.recover(operation.get());verifyNoInteractions(git);
    }
    @Test void recoveryNeverPublishesUnregisteredCandidateAndWaitsForLiveLease() {
        var preparing=new SourcePublicationRepository.Operation(UUID.randomUUID(),project,sessionId,"key","hash",
                SourcePublicationRepository.State.PREPARING,JSONB.valueOf("{}"),null,null);operation.set(preparing);
        session.set(new SourceRepairSession(sessionId,project,actor,null,null,expected.kind(),a,2,1,SourceRepairSession.Status.PUBLISHING,
                OffsetDateTime.now().plusMinutes(1),expected.candidatePath()));
        service.recover(preparing);assertThat(operation.get().state()).isEqualTo(SourcePublicationRepository.State.PREPARING);
        session.set(new SourceRepairSession(sessionId,project,actor,null,null,expected.kind(),a,2,1,SourceRepairSession.Status.PUBLISHING,
                OffsetDateTime.now().minusMinutes(1),expected.candidatePath()));
        service.recover(preparing);assertThat(operation.get().state()).isEqualTo(SourcePublicationRepository.State.ABORTED);
        assertThat(session.get().status()).isEqualTo(SourceRepairSession.Status.EXPIRED);assertThat(workspace.get().headCommit()).isEqualTo(a);
        verifyNoInteractions(git,sources);
    }
    private Map<String,Object> publish(String hash) throws Exception { return service.publish(expected,null,root.resolve("source"),"key",hash,"修复","Repair"); }
    @Test void invalidDescriptionOrContextIsRejectedWithoutCreatingOperation() {
        for(String summary:new String[]{null," ","x".repeat(4097)})
            assertThatThrownBy(()->service.publish(expected,null,root,"key","hash",summary,"Repair")).extracting("code").isEqualTo("SOURCE_REQUEST_INVALID");
        for(String english:new String[]{null,"x".repeat(4097)})
            assertThatThrownBy(()->service.publish(expected,null,root,"key","hash","修复",english)).extracting("code").isEqualTo("SOURCE_REQUEST_INVALID");
        assertThatThrownBy(()->service.publish(expected,mock(cn.rvport.backend.worker.TaskExecutionContext.class),root,"key","hash","修复","Repair"))
                .extracting("code").isEqualTo("SOURCE_REPAIR_LEASE_LOST");
        verifyNoInteractions(operations,git);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"lease","prepared","advance","published","registered","release","aborted"})
    void failedCompareAndSetNeverReportsSuccessfulPublication(String fault)throws Exception {
        switch(fault) {
            case "lease" -> doReturn(false).when(sessions).transition(any(),eq(SourceRepairSession.Status.PUBLISHING));
            case "prepared" -> doReturn(false).when(operations).prepared(any(),any());
            case "advance" -> doReturn(false).when(workspaces).advanceHead(any(),any(),any(),anyLong());
            case "published" -> doReturn(false).when(sessions).transition(any(),eq(SourceRepairSession.Status.PUBLISHED));
            case "registered" -> doReturn(false).when(operations).transition(any(),eq(SourcePublicationRepository.State.REGISTERED),any(),any());
            case "release" -> {when(git.prepare(any(),any(),any(),any())).thenReturn(new ManagedSourceGit.Prepared(a,tree,false));doReturn(false).when(workspaces).releaseLease(any());}
            case "aborted" -> {doThrow(new IOException("disk")).when(git).materialize(any(),any(),any());doReturn(false).when(operations).transition(any(),eq(SourcePublicationRepository.State.ABORTED),any(),any());}
        }
        assertThatThrownBy(()->publish("hash")).isInstanceOfAny(cn.rvport.backend.common.error.ApiException.class,IOException.class);
        verify(git,never()).alignHead(any(),any());assertThat(operation.get().state()).isNotEqualTo(SourcePublicationRepository.State.COMPLETED);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"expired","status","workspace","head","version","generation"})
    void leaseChangedDuringMaterializationCannotRegisterCandidate(String fault)throws Exception {
        doAnswer(call->{
            var old=session.get();session.set(new SourceRepairSession(old.id(),project,actor,null,null,old.kind(),
                    fault.equals("head")?b:a,fault.equals("version")?99:2,fault.equals("generation")?99:1,
                    fault.equals("status")?SourceRepairSession.Status.ABORTED:SourceRepairSession.Status.PUBLISHING,
                    fault.equals("expired")?OffsetDateTime.now().minusSeconds(1):old.expiresAt(),old.candidatePath()));
            if(fault.equals("workspace"))workspace.set(copy(workspace.get(),a,base,SourceWorkspace.State.READY));return null;
        }).when(git).materialize(any(),any(),any());
        assertThatThrownBy(()->publish("hash")).extracting("code").isEqualTo("SOURCE_REPAIR_LEASE_LOST");
        verify(sources,never()).createManaged(any(),any(),any(),any(),any(),anyBoolean(),any());verify(git,never()).alignHead(any(),any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"missing-session","status","missing-record","revision","tree","malformed"})
    void recoveryRejectsUnprovenRegistrationFacts(String fault)throws Exception {
        doThrow(new IllegalStateException("disk")).when(git).alignHead(any(),any());
        assertThatThrownBy(()->publish("hash")).extracting("code").isEqualTo("SOURCE_WORKSPACE_RECOVERY_REQUIRED");
        var prepared=new ObjectMapper().readTree(operation.get().prepared().data());UUID id=UUID.fromString(prepared.path("revisionId").asText());
        when(workspaces.commit(project,b)).thenReturn(fault.equals("missing-record")?Optional.empty():Optional.of(new SourceWorkspaceRepository.Commit(b,a,
                fault.equals("tree")?a:tree,fault.equals("revision")?UUID.randomUUID():id,2,"MANUAL_REPAIR",actor,null,"修复","Repair")));
        if(fault.equals("missing-session"))when(sessions.find(project,sessionId)).thenReturn(Optional.empty());
        if(fault.equals("status")){var old=session.get();session.set(new SourceRepairSession(old.id(),project,actor,null,null,old.kind(),a,2,1,SourceRepairSession.Status.ABORTED,old.expiresAt(),old.candidatePath()));}
        if(fault.equals("malformed")){var old=operation.get();operation.set(new SourcePublicationRepository.Operation(old.id(),project,sessionId,old.key(),old.requestHash(),old.state(),JSONB.valueOf("{"),old.response(),null));}
        clearInvocations(git);assertThatThrownBy(()->service.recover(operation.get())).extracting("code").isEqualTo("SOURCE_WORKSPACE_RECOVERY_REQUIRED");verifyNoInteractions(git);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(SourceRevisionType.class)
    void importRetainsTheImportedIdentityAndCompletesItsReceipt(SourceRevisionType type)throws Exception {
        String key=UUID.randomUUID().toString();var old=expected;
        expected=new SourceRepairSession(sessionId,project,actor,null,null,SourceRepairSession.Kind.IMPORT,a,2,1,old.status(),old.expiresAt(),old.candidatePath());session.set(expected);
        var imported=new SourceRevisionView(UUID.randomUUID(),project,type,"import",null,null,null,b,null,"candidate",null,false,actor,null);
        when(git.importCommit(any(),any(),eq(b),eq(a))).thenReturn(new ManagedSourceGit.Prepared(b,tree,true));
        var result=service.publish(expected,null,root.resolve("source"),key,"hash","导入","Import",imported);
        assertThat(result).containsEntry("status","PUBLISHED");verify(sources).completeImport(UUID.fromString(key),UUID.fromString(result.get("sourceRevisionId").toString()));
        if(type==SourceRevisionType.GIT)verify(git).importCommit(any(),any(),eq(b),eq(a));else verify(git).prepare(any(),any(),eq(a),eq("导入"));
    }
    private SourceWorkspace copy(SourceWorkspace old,String head,UUID revision,SourceWorkspace.State state) {
        return new SourceWorkspace(project,"ARCHIVE",a,a,head,base,revision,state,old.version()+1,1,1,old.repositoryPath());
    }
}
