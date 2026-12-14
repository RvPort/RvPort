package cn.rvport.backend.source.baseline;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static cn.rvport.backend.source.baseline.SourceWorkspaceTests.*;
import cn.rvport.backend.config.RvPortProperties;
import cn.rvport.backend.optimization.OptimizationCycleService;
import cn.rvport.backend.project.ProjectRepository;
import cn.rvport.backend.source.*;
import cn.rvport.backend.task.TaskEventService;
import cn.rvport.backend.worker.TaskExecutionContext;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class SourceImportServiceTests {
    static final String C="c".repeat(40);
    final UUID actor=UUID.randomUUID(),importId=UUID.randomUUID();
    final SourceWorkspaceRepository workspaces=mock(SourceWorkspaceRepository.class);
    final SourceRepository sources=mock(SourceRepository.class);
    final SourceOperationRepository receipts=mock(SourceOperationRepository.class);
    final SourcePublicationRepository publications=mock(SourcePublicationRepository.class);
    final SourcePublicationService publisher=mock(SourcePublicationService.class);
    final SourceLeaseService leases=mock(SourceLeaseService.class);
    final ManagedSourceGit git=mock(ManagedSourceGit.class);
    final ProjectRepository projects=mock(ProjectRepository.class);
    final OptimizationCycleService cycles=mock(OptimizationCycleService.class);
    final SourceWorkspaceEvents events=mock(SourceWorkspaceEvents.class);
    final TaskEventService taskEvents=mock(TaskEventService.class);
    final PlatformTransactionManager tx=mock(PlatformTransactionManager.class);
    @TempDir Path root;
    SourceImportService service;
    @BeforeEach void setup() {
        when(receipts.replay(any(),any(),any(),any(),any())).thenReturn(null);
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service=new SourceImportService(workspaces,sources,receipts,publications,publisher,leases,git,projects,cycles,events,taskEvents,
                new RvPortProperties(new RvPortProperties.Runtime(null,null,null,root.toString()),null,new RvPortProperties.Worker(false)),tx);
    }
    @Test void preflightBlocksLegacyAutoActivationAndUninitializedOldProjectsBeforeIo() {
        assertThat(service.preflight(PROJECT,true)).isEqualTo(new SourceImportService.Expected(null,null));
        when(sources.findActive(PROJECT)).thenReturn(Optional.of(origin(SourceRevisionType.ARCHIVE)));
        assertThatThrownBy(()->service.preflight(PROJECT,false)).hasMessageContaining("初始化");
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(workspace(SourceWorkspace.State.BASELINE_PENDING,true)));
        assertThatThrownBy(()->service.preflight(PROJECT,true)).hasMessageContaining("基线确认");
        assertThat(service.preflight(PROJECT,false).headCommit()).isEqualTo(B);
        for(var state:List.of(SourceWorkspace.State.EDITING,SourceWorkspace.State.RECOVERY_REQUIRED)) {
            when(workspaces.find(PROJECT)).thenReturn(Optional.of(workspace(state,false)));
            assertThatThrownBy(()->service.preflight(PROJECT,false)).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        }
        verifyNoInteractions(git,publisher,leases);
    }
    @Test void expandedOriginIsInheritedFromCurrentHeadAndInitialPublicationCarriesManifest()throws Exception {
        var fact=new cn.rvport.backend.source.submodule.GitOrigin(importId,"flatten-v1","https://example.org/root","dev",A,A,C,null,List.of());
        var imported=origin(SourceRevisionType.GIT).withGitOrigin(fact);
        assertThat(service.usesExpandedOrigin(PROJECT)).isFalse();
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(workspace(SourceWorkspace.State.READY,false)));
        when(sources.findById(any())).thenReturn(Optional.of(origin(SourceRevisionType.GIT)));
        assertThat(service.usesExpandedOrigin(PROJECT)).isFalse();
        when(sources.findById(any())).thenReturn(Optional.of(imported));assertThat(service.usesExpandedOrigin(PROJECT)).isTrue();
        when(workspaces.find(PROJECT)).thenReturn(Optional.empty());
        when(git.importCommit(any(),any(),eq(A),isNull())).thenReturn(new ManagedSourceGit.Prepared(A,C,true));
        when(sources.createManaged(any(),any(),any(),any(),any(),eq(true),eq(actor))).thenAnswer(call->imported);
        assertThat(service.publish(imported,importId,new SourceImportService.Expected(null,null),null).gitOrigin()).isEqualTo(fact);
        verify(sources).createManaged(any(),argThat(s->fact.equals(s.gitOrigin())),eq(A),any(),any(),eq(true),eq(actor));
    }
    @Test void firstArchiveOrGitImportCreatesFixedBaselineEvenWithoutActivateFlag() throws Exception {
        for(var type:SourceRevisionType.values()) {
            var origin=origin(type);var prepared=new ManagedSourceGit.Prepared(A,C,true);
            when(git.prepare(any(),any(),isNull(),any())).thenReturn(prepared);when(git.importCommit(any(),any(),eq(A),isNull())).thenReturn(prepared);
            when(sources.createManaged(any(),eq(origin),eq(A),any(),eq("note"),eq(true),eq(actor))).thenAnswer(call->
                    new SourceRevisionView(call.getArgument(0),PROJECT,type,"v1","source",null,null,A,null,call.getArgument(3),"note",true,actor,null));
            var result=service.publish(origin,importId,new SourceImportService.Expected(null,null),null);
            assertThat(result.active()).isTrue();assertThat(result.gitCommit()).isEqualTo(A);
            verify(workspaces).initialize(argThat(w->w.headRevisionId().equals(result.id()) && w.headCommit().equals(w.baselineCommit()) && w.version()==1),eq(C),eq(actor),any(),any());
            verify(sources).completeImport(importId,result.id());verify(cycles).createOrReuseActiveCycle(PROJECT,result.id());
        }
        verify(git).prepare(any(),any(),isNull(),any());verify(git).importCommit(any(),any(),eq(A),isNull());verify(git,times(2)).alignHead(any(),eq(A));
    }
    @Test void laterArchiveUsesExclusiveImportLeaseAndDoesNotSwitchActiveRevision() throws Exception {
        var origin=origin(SourceRevisionType.ARCHIVE);var session=session();
        when(leases.claimImport(eq(PROJECT),eq(actor),eq(A),eq(4L),any())).thenReturn(session);
        when(publisher.publish(eq(session),isNull(),any(),eq(importId.toString()),eq(importId.toString()),any(),any(),eq(origin)))
                .thenReturn(Map.of("sourceRevisionId",HEAD.toString()));
        var registered=new SourceRevisionView(HEAD,PROJECT,SourceRevisionType.ARCHIVE,"v2","source",null,null,B,null,"fixed",null,false,actor,null);
        when(sources.findById(HEAD)).thenReturn(Optional.of(registered));
        assertThat(service.publish(origin,importId,new SourceImportService.Expected(A,4L),null)).isEqualTo(registered);
        verify(sources).completeImport(importId,HEAD);verify(sources,never()).clearActive(any());verifyNoInteractions(cycles,git);
        verify(receipts).remember(eq(PROJECT),eq(actor),eq("IMPORT"),eq(importId.toString()),eq(importId.toString()),eq(Map.of("sourceRevisionId",HEAD)));
    }
    @Test void competingFirstImportCannotReplaceExistingWorkspaceAndFailuresAbortCandidate() throws Exception {
        var origin=origin(SourceRevisionType.ARCHIVE);when(git.prepare(any(),any(),any(),any())).thenReturn(new ManagedSourceGit.Prepared(A,C,true));
        when(workspaces.find(PROJECT)).thenReturn(Optional.of(workspace(SourceWorkspace.State.READY,false)));
        assertThatThrownBy(()->service.publish(origin,importId,new SourceImportService.Expected(null,null),null)).hasMessageContaining("替代");
        verify(sources,never()).createManaged(any(),any(),any(),any(),any(),anyBoolean(),any());verify(tx).rollback(any());
        var session=session();when(leases.claimImport(any(),any(),any(),anyLong(),any())).thenReturn(session);
        when(publisher.publish(any(),any(),any(),any(),any(),any(),any(),any())).thenThrow(new java.io.IOException("fixture"));
        assertThatThrownBy(()->service.publish(origin,importId,new SourceImportService.Expected(A,1L),null)).hasMessage("fixture");verify(leases).abort(session,null);
    }
    @Test void durableReceiptReplaysWithoutGitOrLeaseAndBadIdentityFails() throws Exception {
        var origin=origin(SourceRevisionType.GIT);when(receipts.replay(PROJECT,actor,"IMPORT",importId.toString(),importId.toString())).thenReturn(Map.of("sourceRevisionId",origin.id()));
        when(sources.findById(origin.id())).thenReturn(Optional.of(origin));
        assertThat(service.publish(origin,importId,new SourceImportService.Expected(null,null),null)).isSameAs(origin);verifyNoInteractions(git,leases,publisher);
        for(var expected:Arrays.asList(null,new SourceImportService.Expected(A,null),new SourceImportService.Expected(null,1L)))
            assertThatThrownBy(()->service.publish(origin,importId,expected,null)).hasMessageContaining("替代");
    }
    private SourceRevisionView origin(SourceRevisionType type) {
        return new SourceRevisionView(BASE,PROJECT,type,"v1","source",null,null,A,null,root.resolve("incoming").toString(),"note",false,actor,null);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"registered","incomplete","invalid-response","no-response","foreign-revision"})
    void importReplayRecoversOnlyRegisteredMatchingSource(String scenario) {
        var origin=origin(SourceRevisionType.GIT);UUID opId=UUID.randomUUID();
        var response=org.jooq.JSONB.valueOf(scenario.equals("invalid-response")?"{":"{\"sourceRevisionId\":\""+BASE+"\"}");
        var operation=new SourcePublicationRepository.Operation(opId,PROJECT,UUID.randomUUID(),importId.toString(),importId.toString(),
                scenario.equals("incomplete")?SourcePublicationRepository.State.REGISTERED:SourcePublicationRepository.State.COMPLETED,
                org.jooq.JSONB.valueOf("{}"),scenario.equals("no-response")?null:response,null);
        when(publications.findImport(PROJECT,actor,importId.toString())).thenReturn(Optional.of(operation));
        when(publications.find(PROJECT,opId)).thenReturn(Optional.of(operation));
        when(sources.findById(BASE)).thenReturn(Optional.of(scenario.equals("foreign-revision")?new SourceRevisionView(BASE,UUID.randomUUID(),SourceRevisionType.GIT,null,null,null,null,A,null,"fixed",null,false,actor,null):origin));
        if(scenario.equals("no-response")) {assertThat(service.replay(PROJECT,actor,importId,null)).isNull();verifyNoInteractions(publisher);}
        else if(scenario.equals("registered")) {assertThat(service.replay(PROJECT,actor,importId,null)).isSameAs(origin);verify(sources).completeImport(importId,BASE);}
        else assertThatThrownBy(()->service.replay(PROJECT,actor,importId,null)).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        verifyNoInteractions(git,leases);
    }
    @Test void taskImportBindsActualActorAndAttemptAndReusesReceiptWithoutFinishingTwice()throws Exception {
        var context=mock(TaskExecutionContext.class);UUID task=UUID.randomUUID();
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(task,PROJECT,"SOURCE_IMPORT",cn.rvport.backend.task.TaskStatus.RUNNING,0,null,actor,null,null,null,null,60,null,null,0));
        doAnswer(call->((java.util.function.Supplier<?>)call.getArgument(0)).get()).when(context).publish(any());
        var origin=origin(SourceRevisionType.GIT);var session=session();
        when(leases.beginTask(eq(context),eq(SourceRepairSession.Kind.IMPORT),eq(A),eq(4L),any())).thenReturn(session);
        when(publisher.publish(any(),eq(context),any(),any(),any(),any(),any(),eq(origin))).thenReturn(Map.of("sourceRevisionId",BASE));
        when(sources.findById(BASE)).thenReturn(Optional.of(origin));
        when(receipts.replay(any(),any(),any(),any(),any())).thenReturn(null,Map.of("sourceRevisionId",BASE));
        assertThat(service.publish(origin,importId,new SourceImportService.Expected(A,4L),context)).isSameAs(origin);
        verify(context).publish(any());verify(sources,never()).completeImport(any(),any());
        for(var identity:List.of(new cn.rvport.backend.task.TaskView(task,UUID.randomUUID(),"SOURCE_IMPORT",cn.rvport.backend.task.TaskStatus.RUNNING,0,null,actor,null,null,null,null,60,null,null,0),
                new cn.rvport.backend.task.TaskView(task,PROJECT,"SOURCE_IMPORT",cn.rvport.backend.task.TaskStatus.RUNNING,0,null,UUID.randomUUID(),null,null,null,null,60,null,null,0))) {
            when(context.task()).thenReturn(identity);
            assertThatThrownBy(()->service.publish(origin,importId,new SourceImportService.Expected(A,4L),context)).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
        }
    }
    @Test void anotherLegacyActiveRevisionAndConcurrentReceiptCannotBeOverwritten()throws Exception {
        var origin=origin(SourceRevisionType.ARCHIVE);when(git.prepare(any(),any(),any(),any())).thenReturn(new ManagedSourceGit.Prepared(A,C,true));
        when(sources.findActive(PROJECT)).thenReturn(Optional.of(origin));
        assertThatThrownBy(()->service.publish(origin,importId,new SourceImportService.Expected(null,null),null)).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
        when(receipts.replay(any(),any(),any(),any(),any())).thenReturn(null,Map.of("sourceRevisionId",BASE));when(sources.findById(BASE)).thenReturn(Optional.of(origin));
        assertThat(service.publish(origin,importId,new SourceImportService.Expected(null,null),null)).isSameAs(origin);
        verify(sources,never()).createManaged(any(),any(),any(),any(),any(),anyBoolean(),any());
    }
    private SourceRepairSession session() {return new SourceRepairSession(UUID.randomUUID(),PROJECT,actor,null,null,SourceRepairSession.Kind.IMPORT,A,5,2,
            SourceRepairSession.Status.ACTIVE,java.time.OffsetDateTime.now().plusMinutes(5),root.resolve("candidate").toString());}
}
