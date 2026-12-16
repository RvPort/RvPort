package cn.rvport.backend.source.baseline;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static cn.rvport.backend.source.baseline.SourceWorkspaceTests.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.jooq.JSONB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class SourceLeaseServiceTests {
    @TempDir Path root;
    final SourceWorkspaceRepository workspaces=mock(SourceWorkspaceRepository.class);
    final SourceRepairRepository sessions=mock(SourceRepairRepository.class);
    final ManagedSourceGit git=mock(ManagedSourceGit.class);
    final PlatformTransactionManager manager=mock(PlatformTransactionManager.class);
    final Clock clock=Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"),ZoneOffset.UTC);
    SourceLeaseService service;
    @BeforeEach void setup() throws IOException {
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service=new SourceLeaseService(workspaces,sessions,git,manager,clock,mock(SourceWorkspaceEvents.class));
        doAnswer(call->{java.nio.file.Files.createDirectories(call.getArgument(2,Path.class));return null;}).when(git).materialize(any(),any(),any());
    }
    @Test void candidatePreparationIsOutsideTransactionAndAbortRestoresDatabaseState() throws Exception {
        var ready=ready();var editing=editing();
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(ready),Optional.of(editing));
        when(workspaces.acquireLease(ready)).thenReturn(true);
        doAnswer(call->{var session=call.getArgument(0,SourceRepairSession.class);
            when(sessions.find(PROJECT,session.id())).thenReturn(Optional.of(session));return null;}).when(sessions).insert(any(),any());
        var actual=service.beginManual(PROJECT,PROJECT,A,3,JSONB.valueOf("{}"));
        assertThat(actual.expectedVersion()).isEqualTo(4);assertThat(actual.leaseGeneration()).isEqualTo(3);
        assertThat(actual.candidatePath()).startsWith(root.toString()).endsWith("source");
        var order=inOrder(manager,git);order.verify(manager).commit(any());order.verify(git).materialize(eq(root.resolve("repo.git")),eq(A),any());
        when(sessions.transition(actual,SourceRepairSession.Status.ABORTED)).thenReturn(true);when(workspaces.releaseLease(editing)).thenReturn(true);
        service.abort(actual,null);verify(workspaces).releaseLease(editing);
        when(sessions.heartbeat(any(),any(),any())).thenReturn(true);service.heartbeat(actual,null);
        when(sessions.heartbeat(any(),any(),any())).thenReturn(false);
        assertThatThrownBy(()->service.heartbeat(actual,null)).hasMessageContaining("失效");
    }
    @Test void preparationFailureReleasesOwnedLeaseWithoutPublishingAnything() throws Exception {
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(ready()),Optional.of(editing()));
        when(workspaces.acquireLease(any())).thenReturn(true);
        doAnswer(call->{var session=call.getArgument(0,SourceRepairSession.class);when(sessions.find(PROJECT,session.id())).thenReturn(Optional.of(session));
            when(sessions.transition(session,SourceRepairSession.Status.ABORTED)).thenReturn(true);return null;}).when(sessions).insert(any(),any());
        when(workspaces.releaseLease(any())).thenReturn(true);doThrow(new IOException("missing-object")).when(git).materialize(any(),any(),any());
        assertThatThrownBy(()->service.beginManual(PROJECT,PROJECT,A,3,JSONB.valueOf("{}"))).hasMessage("missing-object");
        verify(sessions).transition(any(),eq(SourceRepairSession.Status.ABORTED));verify(workspaces,never()).advanceHead(any(),any(),any(),anyLong());
    }
    @Test void competingOrStaleRequestsDoNotCreateCandidate() {
        when(workspaces.find(PROJECT)).thenReturn(Optional.empty());
        assertThatThrownBy(()->service.beginManual(PROJECT,PROJECT,A,3,JSONB.valueOf("{}"))).hasMessageContaining("初始化");
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(ready()));
        assertThatThrownBy(()->service.beginManual(PROJECT,PROJECT,B,3,JSONB.valueOf("{}"))).hasMessageContaining("变化");
        assertThatThrownBy(()->service.beginManual(PROJECT,PROJECT,A,3,JSONB.valueOf("{}"))).hasMessageContaining("变化");
        when(sessions.active(PROJECT)).thenReturn(Optional.of(session(OffsetDateTime.now(clock).plusMinutes(1))));
        assertThatThrownBy(()->service.beginManual(PROJECT,PROJECT,A,3,JSONB.valueOf("{}"))).hasMessageContaining("变化");
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(editing()));
        assertThatThrownBy(()->service.beginManual(PROJECT,PROJECT,A,4,JSONB.valueOf("{}"))).hasMessageContaining("编辑");
        verifyNoInteractions(git);
    }
    @Test void expiryRecoveryRechecksLeaseAndNeverExpiresRefreshedOrPublishedSession() {
        var expired=session(OffsetDateTime.now(clock).minusSeconds(1));
        when(sessions.expired(any(),eq(100))).thenReturn(List.of(expired));when(sessions.find(PROJECT,expired.id())).thenReturn(Optional.of(expired));
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(editing()));
        when(sessions.transition(expired,SourceRepairSession.Status.EXPIRED)).thenReturn(true);when(workspaces.releaseLease(any())).thenReturn(true);
        assertThat(service.expireIdleSessions()).isEqualTo(1);
        when(sessions.find(PROJECT,expired.id())).thenReturn(Optional.of(session(OffsetDateTime.now(clock).plusMinutes(1))));
        assertThat(service.expireIdleSessions()).isZero();
        when(sessions.find(PROJECT,expired.id())).thenReturn(Optional.empty());assertThat(service.expireIdleSessions()).isZero();
        when(sessions.find(PROJECT,expired.id())).thenReturn(Optional.of(expired));when(workspaces.find(PROJECT)).thenReturn(Optional.of(ready()));
        assertThat(service.expireIdleSessions()).isZero();
        verify(manager).rollback(any());
    }
    @Test void terminalTaskReleasesOwnUnpublishedLeaseWithoutWaitingForExpiry() {
        var manual=session(OffsetDateTime.now(clock).plusMinutes(15));UUID task=UUID.randomUUID();
        var cancelled=new SourceRepairSession(manual.id(),PROJECT,PROJECT,task,UUID.randomUUID(),SourceRepairSession.Kind.AI_REPAIR,
                A,4,3,SourceRepairSession.Status.ACTIVE,manual.expiresAt(),manual.candidatePath());
        when(sessions.expired(any(),eq(100))).thenReturn(List.of(cancelled));
        when(sessions.find(PROJECT,cancelled.id())).thenReturn(Optional.of(cancelled));
        when(sessions.taskTerminal(PROJECT,task)).thenReturn(true);
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(editing()));
        when(sessions.transition(cancelled,SourceRepairSession.Status.ABORTED)).thenReturn(true);
        when(workspaces.releaseLease(any())).thenReturn(true);
        assertThat(service.expireIdleSessions()).isOne();
        verify(workspaces).releaseLease(editing());verifyNoInteractions(git);
        when(sessions.taskTerminal(PROJECT,task)).thenReturn(false);
        assertThat(service.expireIdleSessions()).isZero();
    }
    @Test void oneBrokenExpiredSessionDoesNotStarveOtherProjects() {
        UUID other=UUID.randomUUID();var good=session(OffsetDateTime.now(clock).minusSeconds(1));
        var broken=new SourceRepairSession(UUID.randomUUID(),other,other,null,null,SourceRepairSession.Kind.MANUAL_REPAIR,A,4,3,
                SourceRepairSession.Status.ACTIVE,good.expiresAt(),"private");
        when(sessions.expired(any(),eq(100))).thenReturn(List.of(broken,good));
        when(sessions.find(other,broken.id())).thenReturn(Optional.of(broken));
        when(sessions.find(PROJECT,good.id())).thenReturn(Optional.of(good));when(workspaces.find(PROJECT)).thenReturn(Optional.of(editing()));
        when(sessions.transition(good,SourceRepairSession.Status.EXPIRED)).thenReturn(true);when(workspaces.releaseLease(any())).thenReturn(true);
        assertThat(service.expireIdleSessions()).isEqualTo(1);verify(workspaces).releaseLease(editing());verify(manager).rollback(any());
    }
    @Test void absentOrReplacedSessionsCannotPublishOrReleaseLease() {
        var expected=session(OffsetDateTime.now(clock).plusMinutes(1));
        assertThatThrownBy(()->service.requireActive(expected)).hasMessageContaining("失效");
        when(sessions.find(PROJECT,expected.id())).thenReturn(Optional.of(new SourceRepairSession(expected.id(),PROJECT,PROJECT,null,null,
                SourceRepairSession.Kind.MANUAL_REPAIR,A,4,4,SourceRepairSession.Status.ACTIVE,expected.expiresAt(),expected.candidatePath())));
        assertThatThrownBy(()->service.requireActive(expected)).hasMessageContaining("失效");
    }
    private SourceWorkspace ready() { return new SourceWorkspace(PROJECT,"ARCHIVE",A,A,A,BASE,BASE,SourceWorkspace.State.READY,3,1,2,root.resolve("repo.git").toString()); }
    @Test void preparedManualWorkspaceCanBeReusedButTaskSessionsCannotUseManualPort()throws Exception {
        var manual=session(OffsetDateTime.now(clock).plusMinutes(1));
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(editing()));when(sessions.find(PROJECT,manual.id())).thenReturn(Optional.of(manual));
        java.nio.file.Files.createDirectories(Path.of(manual.candidatePath()));assertThat(service.prepareManual(manual)).isSameAs(manual);verifyNoInteractions(git);
        var task=new SourceRepairSession(manual.id(),PROJECT,PROJECT,UUID.randomUUID(),UUID.randomUUID(),SourceRepairSession.Kind.AI_REPAIR,A,4,3,
                SourceRepairSession.Status.ACTIVE,manual.expiresAt(),manual.candidatePath());
        assertThatThrownBy(()->service.prepareManual(task)).extracting("code").isEqualTo("SOURCE_REPAIR_LEASE_LOST");
        var invalidManual=new SourceRepairSession(manual.id(),PROJECT,PROJECT,task.taskId(),task.attemptId(),manual.kind(),A,4,3,manual.status(),manual.expiresAt(),manual.candidatePath());
        assertThatThrownBy(()->service.prepareManual(invalidManual)).extracting("code").isEqualTo("SOURCE_REPAIR_LEASE_LOST");
    }
    @Test void taskLeaseIsFencedForPreparationHeartbeatAndAbort()throws Exception {
        var context=mock(cn.rvport.backend.worker.TaskExecutionContext.class);UUID task=UUID.randomUUID(),attempt=UUID.randomUUID();
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(task,PROJECT,"AI_MIGRATION",cn.rvport.backend.task.TaskStatus.RUNNING,0,null,PROJECT,null,null,null,null,60,null,null,0));
        when(context.attemptId()).thenReturn(attempt);doAnswer(call->((java.util.function.Supplier<?>)call.getArgument(0)).get()).when(context).publish(any());
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(ready()),Optional.of(editing()));when(workspaces.acquireLease(any())).thenReturn(true);
        doAnswer(call->{var value=call.getArgument(0,SourceRepairSession.class);when(sessions.find(PROJECT,value.id())).thenReturn(Optional.of(value));return null;}).when(sessions).insert(any(),any());
        assertThatThrownBy(()->service.claimTask(context,SourceRepairSession.Kind.MANUAL_REPAIR,A,3,JSONB.valueOf("{}"))).hasMessage("SOURCE_TASK_KIND_INVALID");
        var session=service.beginTask(context,SourceRepairSession.Kind.AI_REPAIR,A,3,JSONB.valueOf("{}"));
        assertThat(session.taskId()).isEqualTo(task);assertThat(session.attemptId()).isEqualTo(attempt);
        when(sessions.heartbeat(any(),any(),any())).thenReturn(true);service.heartbeat(session,context);
        assertThatThrownBy(()->service.abort(session,null)).extracting("code").isEqualTo("SOURCE_REPAIR_LEASE_LOST");
        assertThatThrownBy(()->service.heartbeat(session(OffsetDateTime.now(clock).plusMinutes(1)),context)).extracting("code").isEqualTo("SOURCE_REPAIR_LEASE_LOST");
        when(sessions.transition(session,SourceRepairSession.Status.ABORTED)).thenReturn(true);when(workspaces.releaseLease(any())).thenReturn(true);
        service.abort(session,context);verify(context,atLeast(3)).publish(any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"published","generation","workspace","head","version","session-cas","workspace-cas"})
    void expiredLeaseRecoveryNeverReleasesAnotherOwner(String fault) {
        var old=session(OffsetDateTime.now(clock).minusSeconds(1));
        var current=new SourceRepairSession(old.id(),PROJECT,PROJECT,null,null,old.kind(),fault.equals("head")?B:A,
                fault.equals("version")?5:4,fault.equals("generation")?4:3,fault.equals("published")?SourceRepairSession.Status.PUBLISHED:old.status(),old.expiresAt(),old.candidatePath());
        when(sessions.expired(any(),eq(100))).thenReturn(List.of(old));when(sessions.find(PROJECT,old.id())).thenReturn(Optional.of(current));
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(fault.equals("workspace")?new SourceWorkspace(PROJECT,"ARCHIVE",A,A,A,BASE,BASE,SourceWorkspace.State.RECOVERY_REQUIRED,4,1,3,root.resolve("repo.git").toString()):editing()));
        when(sessions.transition(current,SourceRepairSession.Status.EXPIRED)).thenReturn(!fault.equals("session-cas"));
        when(workspaces.releaseLease(any())).thenReturn(!fault.equals("workspace-cas"));
        assertThat(service.expireIdleSessions()).isZero();verify(workspaces,never()).advanceHead(any(),any(),any(),anyLong());
    }
    @Test void concurrentFileAtCandidateIsRejectedAndCleanupFailureDoesNotHideOriginalError()throws Exception {
        var manual=session(OffsetDateTime.now(clock).plusMinutes(1));
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(editing()));when(sessions.find(PROJECT,manual.id())).thenReturn(Optional.of(manual));
        java.nio.file.Files.writeString(Path.of(manual.candidatePath()),"unexpected file");
        assertThatThrownBy(()->service.prepareManual(manual)).isInstanceOf(IOException.class).hasMessage("SOURCE_CANDIDATE_INVALID");
        assertThat(java.nio.file.Files.readString(Path.of(manual.candidatePath()))).isEqualTo("unexpected file");
        verify(sessions).transition(manual,SourceRepairSession.Status.ABORTED);
    }
    @Test void manualAndImportMayEditPendingHeadButAiRepairCannot()throws Exception {
        var pending=new SourceWorkspace(PROJECT,"ARCHIVE",A,A,B,BASE,HEAD,SourceWorkspace.State.BASELINE_PENDING,3,1,2,root.resolve("repo.git").toString());
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(pending));when(workspaces.acquireLease(pending)).thenReturn(true);
        assertThat(service.claimImport(PROJECT,PROJECT,B,3,JSONB.valueOf("{}")).kind()).isEqualTo(SourceRepairSession.Kind.IMPORT);
        assertThat(service.claimRevert(PROJECT,PROJECT,B,3,JSONB.valueOf("{}")).kind()).isEqualTo(SourceRepairSession.Kind.AI_REVERT);
        assertThat(service.claimManual(PROJECT,PROJECT,B,3,JSONB.valueOf("{}")).expectedHead()).isEqualTo(B);
    }
    @Test void verifyRepairClaimBindsVerifyTaskWithoutAttemptAndSkipsAnalysisGate()throws Exception {
        // VERIFY_REPAIR：task 溯源 verify 任务、attempt 为空（API 发布形态）、不设 analysis 前置
        var ready=ready();
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(ready));when(workspaces.acquireLease(ready)).thenReturn(true);
        UUID task=UUID.randomUUID(),creator=UUID.randomUUID();
        var session=service.claimVerifyRepair(PROJECT,creator,task,A,3,JSONB.valueOf("{}"));
        assertThat(session.kind()).isEqualTo(SourceRepairSession.Kind.VERIFY_REPAIR);
        assertThat(session.taskId()).isEqualTo(task);assertThat(session.attemptId()).isNull();
        assertThat(session.actorId()).isEqualTo(creator);
        assertThat(session.expectedHead()).isEqualTo(A);assertThat(session.expectedVersion()).isEqualTo(4);
        var pending=new SourceWorkspace(PROJECT,"ARCHIVE",A,A,B,BASE,HEAD,SourceWorkspace.State.BASELINE_PENDING,3,1,2,root.resolve("repo.git").toString());
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(pending));when(workspaces.acquireLease(pending)).thenReturn(true);
        assertThat(service.claimVerifyRepair(PROJECT,creator,task,B,3,JSONB.valueOf("{}")).expectedHead()).isEqualTo(B);
        // 任务态通道不得使用 VERIFY_REPAIR（attempt 只属执行中的任务会话）
        var context=mock(cn.rvport.backend.worker.TaskExecutionContext.class);
        assertThatThrownBy(()->service.claimTask(context,SourceRepairSession.Kind.VERIFY_REPAIR,A,3,JSONB.valueOf("{}")))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void optimizeRepairClaimBindsOptimizeTaskWithoutAttemptAndSkipsAnalysisGate()throws Exception {
        // OPTIMIZE_REPAIR：task 溯源 optimize 任务、attempt 为空（任务内收尾发布形态）、不设 analysis 前置
        var ready=ready();
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(ready));when(workspaces.acquireLease(ready)).thenReturn(true);
        UUID task=UUID.randomUUID(),creator=UUID.randomUUID();
        var session=service.claimOptimizeRepair(PROJECT,creator,task,A,3,JSONB.valueOf("{}"));
        assertThat(session.kind()).isEqualTo(SourceRepairSession.Kind.OPTIMIZE_REPAIR);
        assertThat(session.taskId()).isEqualTo(task);assertThat(session.attemptId()).isNull();
        assertThat(session.actorId()).isEqualTo(creator);
        assertThat(session.expectedHead()).isEqualTo(A);assertThat(session.expectedVersion()).isEqualTo(4);
        // BASELINE_PENDING 工作区同样可领取（发布链上连续②③发布不互相阻塞）
        var pending=new SourceWorkspace(PROJECT,"ARCHIVE",A,A,B,BASE,HEAD,SourceWorkspace.State.BASELINE_PENDING,3,1,2,root.resolve("repo.git").toString());
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(pending));when(workspaces.acquireLease(pending)).thenReturn(true);
        assertThat(service.claimOptimizeRepair(PROJECT,creator,task,B,3,JSONB.valueOf("{}")).expectedHead()).isEqualTo(B);
        // 任务态通道不得使用 OPTIMIZE_REPAIR（同 VERIFY_REPAIR：attempt 空是身份约束）
        var context=mock(cn.rvport.backend.worker.TaskExecutionContext.class);
        assertThatThrownBy(()->service.claimTask(context,SourceRepairSession.Kind.OPTIMIZE_REPAIR,A,3,JSONB.valueOf("{}")))
                .isInstanceOf(IllegalArgumentException.class);
    }
    private SourceWorkspace editing() { return new SourceWorkspace(PROJECT,"ARCHIVE",A,A,A,BASE,BASE,SourceWorkspace.State.EDITING,4,1,3,root.resolve("repo.git").toString()); }
    private SourceRepairSession session(OffsetDateTime expires) { return new SourceRepairSession(BASE,PROJECT,PROJECT,null,null,SourceRepairSession.Kind.MANUAL_REPAIR,A,4,3,
            SourceRepairSession.Status.ACTIVE,expires,root.resolve("candidate").toString()); }
}
