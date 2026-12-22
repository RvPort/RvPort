package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.source.baseline.*;
import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.jooq.JSONB;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class MigrationRollbackServiceTests {
    @TempDir Path root;
    UUID project=UUID.randomUUID(),runId=UUID.randomUUID(),actor=UUID.randomUUID(),task=UUID.randomUUID(),revision=UUID.randomUUID(),report=UUID.randomUUID();
    String projectBase="a".repeat(40),projectHead="b".repeat(40),projectRevert="c".repeat(40),base,head;
    ObjectMapper mapper=new ObjectMapper().findAndRegisterModules();
    SourceWorkspaceRepository workspaces=mock(SourceWorkspaceRepository.class);
    SourceRepairRepository sessions=mock(SourceRepairRepository.class);
    SourceLeaseService leases=mock(SourceLeaseService.class);
    SourcePublicationService publications=mock(SourcePublicationService.class);
    SourcePublicationRepository publicationOps=mock(SourcePublicationRepository.class);
    SourceMigrationPublicationRepository mappings=mock(SourceMigrationPublicationRepository.class);
    MigrationRollbackRepository operations=mock(MigrationRollbackRepository.class);
    AiMigrationRepository runs=mock(AiMigrationRepository.class);
    MigrationRepoService repo=new MigrationRepoService();
    ManagedSourceGit git=new ManagedSourceGit(new ManagedGitProcess());
    MigrationRunArtifacts artifacts=mock(MigrationRunArtifacts.class);
    MigrationStatusWriter statuses=mock(MigrationStatusWriter.class);
    PlatformTransactionManager manager=mock(PlatformTransactionManager.class);
    AtomicReference<MigrationRollbackRepository.Operation> stored=new AtomicReference<>();
    SourceRepairSession session;
    AiMigrationRunView run;
    MigrationRollbackService service;
    Path path;
    @BeforeEach void setup()throws Exception {
        path=root.resolve("runs").resolve(runId.toString());
        for(String part:List.of("baseline","input","source"))Files.createDirectories(path.resolve(part));
        Files.writeString(path.resolve("source/a.c"),"baseline\n");Files.writeString(path.resolve("baseline/a.c"),"baseline\n");
        Files.writeString(path.resolve("input/items.json"),"{}");
        repo.initialize(path);base=repo.commitFirstInit(path);
        Files.writeString(path.resolve("source/a.c"),"fixed\n");head=repo.commitAgentFinish(path);
        var workspace=new SourceWorkspace(project,"ARCHIVE",projectBase,projectBase,projectHead,revision,UUID.randomUUID(),SourceWorkspace.State.BASELINE_PENDING,3,1,1,root.resolve("project/repo.git").toString());
        Files.createDirectories(root.resolve("project"));when(workspaces.find(project)).thenReturn(Optional.of(workspace));
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        session=new SourceRepairSession(UUID.randomUUID(),project,actor,null,null,SourceRepairSession.Kind.AI_REVERT,projectHead,4,2,
                SourceRepairSession.Status.ACTIVE,OffsetDateTime.now().plusMinutes(15),root.resolve("candidate").toString());
        when(leases.claimRevert(eq(project),eq(actor),eq(projectHead),eq(3L),any())).thenReturn(session);
        when(sessions.find(project,session.id())).thenReturn(Optional.of(session));
        run=new AiMigrationRunView(runId,project,task,null,revision,"SUCCEEDED",Map.of("effectivePublicationVersion",1L,"projectedItemIds",List.of("finding:1")),1,1,0,0,null,null,null,null,null);
        when(runs.findRun(runId)).thenReturn(Optional.of(run));when(runs.reportIdOf(runId)).thenReturn(Optional.of(report));
        when(runs.reportItemsFor(report)).thenReturn(List.of(Map.of("originalSnapshot",Map.of("filePath","a.c","evidence",Map.of("scannerFindingId","finding:1"))),
                Map.of("originalSnapshot",Map.of("filePath","a.c","evidence",Map.of("scannerFindingId","not-projected"))),Map.of("originalSnapshot",Map.of())));
        when(mappings.latest(project,runId)).thenReturn(Optional.of(mapping(1,projectHead,head)));
        when(mappings.register(eq(project),eq(runId),any(),eq(projectHead),eq(projectRevert),eq(base),any(),any(),eq(2L)))
                .thenAnswer(call->mapping(2,projectRevert,call.getArgument(6)));
        when(operations.find(eq(runId),eq(actor),anyString())).thenAnswer(call->Optional.ofNullable(stored.get()));
        when(operations.get(any())).thenAnswer(call->stored.get());when(operations.nextVersion(runId)).thenReturn(2L);
        doAnswer(call->{stored.set(call.getArgument(0));return null;}).when(operations).insert(any());
        doAnswer(call->{mutate(node->{node.put("state","PREPARED");node.put("marker",(String)call.getArgument(1));});return null;}).when(operations).prepared(any(),anyString());
        doAnswer(call->{var old=stored.get();stored.set(new MigrationRollbackRepository.Operation(old.id(),old.runId(),old.projectId(),old.actorId(),old.sessionId(),old.key(),old.hash(),old.target(),old.targetCommit(),old.priorHead(),old.marker(),old.viewVersion(),call.getArgument(2),"PUBLISHED",call.getArgument(1),null,null));return null;}).when(operations).published(any(),any(),anyLong());
        doAnswer(call->{var old=stored.get();stored.set(new MigrationRollbackRepository.Operation(old.id(),old.runId(),old.projectId(),old.actorId(),old.sessionId(),old.key(),old.hash(),old.target(),old.targetCommit(),old.priorHead(),old.marker(),old.viewVersion(),old.effectiveVersion(),"COMPLETED",old.publication(),call.getArgument(1),null));return null;}).when(operations).complete(any(),any(),any());
        when(artifacts.rebuild(any(),any(),any(),any(),anyLong())).thenReturn(List.of(Map.of("id",UUID.randomUUID().toString(),"version",2)));
        when(publications.publish(any(),isNull(),any(),any(),any(),any(),any())).thenAnswer(call->{
            var publishedSource = (Path)call.getArgument(2);
            if (publishedSource != null && Files.exists(publishedSource.resolve("a.c")))
                assertThat(Files.readString(publishedSource.resolve("a.c"))).isEqualTo("baseline\n");
            return Map.of("status","PUBLISHED","commit",projectRevert,"operationId",UUID.randomUUID().toString());
        });
        service=new MigrationRollbackService(workspaces,sessions,leases,publications,publicationOps,mappings,operations,runs,repo,git,artifacts,statuses,mapper,manager,
                AiMigrationExecutorProperties.forMode("process",root.toString(),root.toString()));
    }
    private SourceMigrationPublicationRepository.Publication mapping(long version,String result,String runResult) {
        return new SourceMigrationPublicationRepository.Publication(runId,version,project,UUID.randomUUID(),projectBase,result,base,runResult,"d".repeat(40),version,OffsetDateTime.now());
    }
    private void mutate(java.util.function.Consumer<ObjectNode> change) {var node=(ObjectNode)mapper.valueToTree(stored.get());change.accept(node);stored.set(mapper.convertValue(node,MigrationRollbackRepository.Operation.class));}
    private AiMigrationHistoryService.RollbackRequest request(String target) {return new AiMigrationHistoryService.RollbackRequest(target,base,projectHead,3L);}

    @Test void hardRollbackPublishesForwardCommitKeepsOldRefsAndIsIdempotent()throws Exception {
        var response=service.rollback(run,path,request("hard"),actor,"rollback-1");
        assertThat(response.state()).isEqualTo("COMPLETED");assertThat(response.effectivePublicationVersion()).isEqualTo(2);
        assertThat(response.runViewVersion()).isEqualTo(2);assertThat(response.publication()).containsEntry("commit",projectRevert);
        assertThat(repo.headHash(path)).contains(response.head());assertThat(Files.readString(path.resolve("source/a.c"))).isEqualTo("baseline\n");
        assertThat(repo.resolveHistoryRef(path,head)).isEqualTo(head);
        verify(statuses).stage(eq(report),eq(runId),eq(2L),any(),eq(revision),eq(List.of(new MigrationStatusWriter.StatusEntry("finding:1","NOT_MIGRATED"))));
        verify(statuses).apply(report,runId,2);verify(runs,never()).finish(any(),any(),anyInt(),anyInt(),anyInt(),anyInt(),any());
        clearInvocations(publications,artifacts,statuses);
        assertThat(service.rollback(run,path,request("hard"),actor,"rollback-1")).isEqualTo(response);
        verifyNoInteractions(publications,artifacts,statuses);
        assertThatThrownBy(()->service.rollback(run,path,request("commit"),actor,"rollback-1")).extracting("code").isEqualTo("SOURCE_IDEMPOTENCY_CONFLICT");
    }
    @Test void softRollbackRetainsIndexAndWorktreeAndDoesNotChangeEffectivePublication()throws Exception {
        Files.writeString(path.resolve("source/a.c"),"uncommitted\n");
        String index=repo.gitRead(path,"write-tree").trim();
        var response=service.rollback(run,path,request("commit"),actor,"soft");
        assertThat(response.state()).isEqualTo("COMPLETED");assertThat(response.effectivePublicationVersion()).isEqualTo(1);
        assertThat(response.publication()).isNull();assertThat(Files.readString(path.resolve("source/a.c"))).isEqualTo("uncommitted\n");
        assertThat(repo.gitRead(path,"write-tree").trim()).isEqualTo(index);
        assertThat(repo.gitRead(path,"show",response.head()+":source/a.c")).isEqualTo("baseline\n");
        verifyNoInteractions(publications,statuses);verify(leases).abort(session,null);
    }
    @Test void workingTreeRestoresCommittedBytesAndUnpublishedHardNeverPublishes()throws Exception {
        Files.writeString(path.resolve("source/a.c"),"local dirt");
        var response=service.rollback(run,path,request("working-tree"),actor,"working");
        assertThat(response.state()).isEqualTo("COMPLETED");assertThat(Files.readString(path.resolve("source/a.c"))).isEqualTo("fixed\n");
        verifyNoInteractions(publications,statuses);
        stored.set(null);when(mappings.latest(project,runId)).thenReturn(Optional.empty());
        response=service.rollback(run,path,new AiMigrationHistoryService.RollbackRequest("hard",base),actor,"unpublished");
        assertThat(response.state()).isEqualTo("COMPLETED");assertThat(Files.readString(path.resolve("source/a.c"))).isEqualTo("baseline\n");
        verifyNoInteractions(publications,statuses);
    }
    @Test void publishedRollbackRequiresExpectedIdentityAndRejectsConcurrentProjectChange() {
        assertThatThrownBy(()->service.rollback(run,path,new AiMigrationHistoryService.RollbackRequest("hard",base),actor,"x"))
                .extracting("code").isEqualTo("SOURCE_EXPECTED_VERSION_REQUIRED");
        assertThatThrownBy(()->service.rollback(run,path,new AiMigrationHistoryService.RollbackRequest("hard",base,projectBase,3L),actor,"x"))
                .extracting("code").isEqualTo("SOURCE_WORKSPACE_CHANGED");
        when(mappings.latest(project,runId)).thenReturn(Optional.of(mapping(1,projectBase,head)));
        assertThatThrownBy(()->service.rollback(run,path,request("hard"),actor,"x")).extracting("code").isEqualTo("SOURCE_WORKSPACE_CHANGED");
        verify(leases,never()).claimRevert(any(),any(),any(),anyLong(),any());assertThat(repo.headHash(path)).contains(head);
    }
    @Test void malformedTargetsForeignCommitsAndConcurrentRollbackFailBeforeMutation() {
        assertThatThrownBy(()->service.rollback(run,path,request("hard"),actor,null)).extracting("code").isEqualTo("SOURCE_REQUEST_INVALID");
        assertThatThrownBy(()->service.rollback(run,path,new AiMigrationHistoryService.RollbackRequest("unknown",base),actor,"x"))
                .extracting("code").isEqualTo("AI_MIGRATION_ROLLBACK_TARGET_INVALID");
        assertThatThrownBy(()->service.rollback(run,path,new AiMigrationHistoryService.RollbackRequest("hard",null),actor,"x"))
                .extracting("code").isEqualTo("AI_MIGRATION_ROLLBACK_COMMIT_REQUIRED");
        assertThatThrownBy(()->service.rollback(run,path,new AiMigrationHistoryService.RollbackRequest("hard","HEAD~1"),actor,"x"))
                .extracting("code").isEqualTo("AI_MIGRATION_REF_NOT_FOUND");
        when(operations.active(runId)).thenReturn(true);
        assertThatThrownBy(()->service.rollback(run,path,request("hard"),actor,"x")).extracting("code").isEqualTo("AI_MIGRATION_ROLLBACK_IN_PROGRESS");
        verifyNoInteractions(publications);assertThat(repo.headHash(path)).contains(head);
    }
    @Test void artifactFailureIsVisibleAndReplaysSamePreparedMarker()throws Exception {
        when(artifacts.rebuild(any(),any(),any(),any(),anyLong())).thenThrow(new java.io.IOException("storage unavailable"));
        var response=service.rollback(run,path,request("hard"),actor,"x");
        assertThat(response.state()).isEqualTo("RECOVERY_REQUIRED");assertThat(stored.get().state()).isEqualTo("PREPARED");
        String marker=stored.get().marker();verifyNoInteractions(publications);assertThat(repo.headHash(path)).contains(head);
        doReturn(List.of()).when(artifacts).rebuild(any(),any(),any(),any(),anyLong());
        response=service.continueOperation(stored.get());assertThat(response.state()).isEqualTo("COMPLETED");assertThat(response.head()).isEqualTo(marker);
    }
    @Test void failedProjectionRecoversPublishedOperationWithoutNewCommit()throws Exception {
        doThrow(new IllegalStateException("database unavailable")).doNothing().when(statuses).apply(report,runId,2L);
        var response=service.rollback(run,path,request("hard"),actor,"x");
        assertThat(response.state()).isEqualTo("RECOVERY_REQUIRED");assertThat(stored.get().state()).isEqualTo("PUBLISHED");
        clearInvocations(publications);
        response=service.continueOperation(stored.get());assertThat(response.state()).isEqualTo("COMPLETED");verifyNoInteractions(publications);
    }
    @Test void partialRollbackNormalizesFindingPathsAndRetainsUncertainEvidence()throws Exception {
        Files.createDirectories(path.resolve("source/目录"));Files.writeString(path.resolve("source/目录/文件.c"),"modified");
        String marker=repo.commitAgentFinish(path);
        List<String> paths=Arrays.asList("./a.c","目录/文件.c","目录\\文件.c","missing.c","../foreign.c","/absolute","C:/foreign","","\u0000");
        var items=new ArrayList<Map<String,Object>>();var ids=new ArrayList<String>();
        for(int n=0;n<paths.size();n++) {String id="finding:"+n;ids.add(id);items.add(Map.of("originalSnapshot",Map.of("filePath",paths.get(n),"evidence",Map.of("scannerFindingId",id))));}
        when(runs.reportItemsFor(report)).thenReturn(items);
        var scoped=new AiMigrationRunView(runId,project,task,null,revision,"SUCCEEDED",Map.of("projectedItemIds",ids),1,1,0,0,null,null,null,null,null);
        List<MigrationStatusWriter.StatusEntry> result=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"rollbackStatuses",scoped,path,base,marker);
        assertThat(result).hasSize(paths.size());
        for(int n=0;n<result.size();n++)assertThat(result.get(n).state()).isEqualTo(n==3?"NOT_MIGRATED":"MIGRATION_PENDING");
    }
    @Test void rollbackStatusesMatchByItemIdWhenEvidenceIdAbsentFromProjection()throws Exception {
        // 新运行：projectedItemIds 是条目 UUID；DB evidence 里是 stable id（不在集合内）
        String marker=repo.commitAgentFinish(path);
        var items=new ArrayList<Map<String,Object>>();
        items.add(Map.of("originalSnapshot",Map.of("id","uuid-item-1","filePath","a.c","evidence",Map.of("scannerFindingId","finding:stable-1"))));
        items.add(Map.of("originalSnapshot",Map.of("id","uuid-item-2","filePath","b.c","evidence",Map.of("scannerFindingId","finding:stable-2"))));
        items.add(Map.of("originalSnapshot",Map.of("id","uuid-item-3","filePath","c.c","evidence",Map.of("scannerFindingId","finding:stable-3"))));
        when(runs.reportItemsFor(report)).thenReturn(items);
        // projected 集合只含前两条的条目 UUID（第三条不在投影集合 → 跳过）
        var scoped=new AiMigrationRunView(runId,project,task,null,revision,"SUCCEEDED",
                Map.of("projectedItemIds",List.of("uuid-item-1","uuid-item-2")),1,1,0,0,null,null,null,null,null);
        List<MigrationStatusWriter.StatusEntry> result=org.springframework.test.util.ReflectionTestUtils
                .invokeMethod(service,"rollbackStatuses",scoped,path,base,marker);
        assertThat(result).extracting(MigrationStatusWriter.StatusEntry::itemId)
                .containsExactly("uuid-item-1","uuid-item-2");
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"null","blank","missing-head","missing-version","uninitialized"})
    void requestBoundariesNeverClaimRepairLease(String scenario) {
        var request=switch(scenario) {
            case "null"->null;case "blank"->new AiMigrationHistoryService.RollbackRequest("hard"," ",projectHead,3L);
            case "missing-head"->new AiMigrationHistoryService.RollbackRequest("hard",base,null,3L);
            case "missing-version"->new AiMigrationHistoryService.RollbackRequest("hard",base,projectHead,null);default->request("hard");
        };
        if(scenario.equals("uninitialized"))when(workspaces.find(project)).thenReturn(Optional.empty());
        assertThatThrownBy(()->service.rollback(run,path,request,actor,"boundaries")).isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        verifyNoInteractions(leases,publications);assertThat(repo.headHash(path)).contains(head);
    }
    @Test void historyGroupsMultiplePublicationVersionsByRunMarker() {
        var one=mapping(1,projectHead,head);var two=mapping(2,projectRevert,head);when(mappings.history(project,runId)).thenReturn(List.of(one,two));
        var history=service.historyMappings(run);assertThat(history.keySet()).containsExactly(head);
        assertThat(history.get(head)).extracting(row->row.get("resultVersion")).containsExactly(1L,2L);
        assertThat(history.get(head).get(1)).containsEntry("projectResultCommit",projectRevert);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"ABORTED","EXPIRED"})
    void unrecoverableLeaseEndsRollbackExplicitlyAndDoesNotPublish(String leaseState)throws Exception {
        when(artifacts.rebuild(any(),any(),any(),any(),anyLong())).thenThrow(SourceWorkspace.conflict("SOURCE_REPAIR_LEASE_LOST"));
        var expired=new SourceRepairSession(session.id(),project,actor,null,null,session.kind(),projectHead,4,2,
                SourceRepairSession.Status.valueOf(leaseState),session.expiresAt(),session.candidatePath());
        when(sessions.find(project,session.id())).thenReturn(Optional.of(expired));
        doAnswer(call->{mutate(node->{node.put("state","FAILED");node.put("reason",(String)call.getArgument(1));});return null;}).when(operations).fail(any(),any());
        var result=service.rollback(run,path,request("hard"),actor,"lost");assertThat(result.state()).isEqualTo("FAILED");
        verify(operations).fail(stored.get().id(),"SOURCE_REPAIR_LEASE_LOST");verifyNoInteractions(publications,statuses);
        org.mockito.Mockito.clearInvocations(artifacts);assertThat(service.continueOperation(stored.get())).isEqualTo(result);verifyNoInteractions(artifacts);
    }
    @Test void registeredProjectPublicationIsRecoveredWithoutCreatingAnotherCommit()throws Exception {
        when(artifacts.rebuild(any(),any(),any(),any(),anyLong())).thenThrow(new java.io.IOException("offline"));
        service.rollback(run,path,request("hard"),actor,"registered");var rollback=stored.get();
        doReturn(List.of()).when(artifacts).rebuild(any(),any(),any(),any(),anyLong());
        UUID operationId=UUID.randomUUID();var receipt=JSONB.valueOf(mapper.writeValueAsString(Map.of("status","PUBLISHED","commit",projectRevert,"operationId",operationId.toString())));
        var operation=new SourcePublicationRepository.Operation(operationId,project,session.id(),"rollback:"+rollback.id(),rollback.hash(),
                SourcePublicationRepository.State.REGISTERED,JSONB.valueOf("{}"),receipt,null);
        when(publicationOps.find(project,session.id(),"rollback:"+rollback.id())).thenReturn(Optional.of(operation));
        when(publicationOps.find(project,operationId)).thenReturn(Optional.of(operation));
        assertThat(service.continueOperation(rollback).state()).isEqualTo("COMPLETED");
        verify(publications).recover(operation);verify(publications,never()).publish(any(),any(),any(),any(),any(),any(),any());
        verify(statuses).apply(report,runId,2);
    }
    @Test void unpublishedRunHasNoEffectiveVersionAndPartialExpectedFieldsAreRejected() {
        when(mappings.latest(project,runId)).thenReturn(Optional.empty());
        for(var request:List.of(new AiMigrationHistoryService.RollbackRequest("hard",base,null,3L),new AiMigrationHistoryService.RollbackRequest("hard",base,projectHead,null)))
            assertThatThrownBy(()->service.rollback(run,path,request,actor,"partial")).extracting("code").isEqualTo("SOURCE_EXPECTED_VERSION_REQUIRED");
        var unpublished=new AiMigrationRunView(runId,project,task,null,revision,"FAILED",Map.of(),1,0,0,1,null,null,null,null,null);
        var result=service.rollback(unpublished,path,new AiMigrationHistoryService.RollbackRequest("hard",base),actor,"never-published");
        assertThat(result.state()).isEqualTo("COMPLETED");assertThat(result.effectivePublicationVersion()).isZero();verifyNoInteractions(publications,statuses);
    }
    @Test void publishNoChangesAndMissingReportSkipProjectionButStillComplete()throws Exception {
        // PREPARED 事务分支：publish 返回 NO_CHANGES（非 PUBLISHED）→ 不登记 mapping、effective 保持原值、
        // 无 validationEvents；PUBLISHED 事务分支：report 缺失 → 跳过 projection，租约照常释放
        when(publications.publish(any(),isNull(),any(),any(),any(),any(),any()))
                .thenReturn(Map.of("status","NO_CHANGES","commit",projectHead));
        when(mappings.register(any(),any(),any(),any(),any(),any(),any(),any(),anyLong()))
                .thenThrow(new IllegalStateException("register must not run for NO_CHANGES"));
        var noReport=new AiMigrationRunView(runId,project,task,null,revision,"SUCCEEDED",
                Map.of("effectivePublicationVersion",1L),1,1,0,0,null,null,null,null,null);
        when(runs.findRun(runId)).thenReturn(Optional.of(noReport));
        when(runs.reportIdOf(runId)).thenReturn(Optional.empty());
        var response=service.rollback(run,path,request("hard"),actor,"no-changes");
        assertThat(response.state()).isEqualTo("COMPLETED");
        assertThat(response.effectivePublicationVersion()).isEqualTo(1L);
        verify(mappings,never()).register(any(),any(),any(),any(),any(),any(),any(),any(),anyLong());
        verify(leases).abort(eq(session),any());
    }
    @Test void publishedRollbackWithValidationEventsEmitsWorkspaceRefresh()throws Exception {
        // validationEvents 注入 + 发布成功：workspace 刷新事件被发出（含事件 bean 的完整链路）
        var taskEvents=mock(cn.rvport.backend.task.TaskEventService.class);
        var bean=new cn.rvport.backend.source.baseline.SourceWorkspaceEvents(taskEvents);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"validationEvents",bean);
        var response=service.rollback(run,path,request("hard"),actor,"with-events");
        assertThat(response.state()).isEqualTo("COMPLETED");
        verify(taskEvents,atLeastOnce()).appendSource(eq(project),isNull(),any(),
                org.mockito.ArgumentMatchers.<Map<String,Object>>any(),anyString(),anyString());
    }
    @Test void concurrentSameRequestReplaysReceiptInsideTransaction() {
        var first=service.rollback(run,path,request("hard"),actor,"race");var completed=stored.get();
        org.mockito.Mockito.clearInvocations(leases,publications,artifacts,statuses);
        when(operations.find(runId,actor,"race")).thenReturn(Optional.empty(),Optional.of(completed));
        assertThat(service.rollback(run,path,request("hard"),actor,"race")).isEqualTo(first);
        verifyNoInteractions(leases,publications,artifacts,statuses);
        var conflicting=new MigrationRollbackRepository.Operation(completed.id(),completed.runId(),completed.projectId(),completed.actorId(),completed.sessionId(),
                completed.key(),"wrong",completed.target(),completed.targetCommit(),completed.priorHead(),completed.marker(),completed.viewVersion(),completed.effectiveVersion(),
                completed.state(),completed.publication(),completed.response(),completed.reason());
        when(operations.find(runId,actor,"race")).thenReturn(Optional.empty(),Optional.of(conflicting));
        assertThatThrownBy(()->service.rollback(run,path,request("hard"),actor,"race")).extracting("code").isEqualTo("SOURCE_IDEMPOTENCY_CONFLICT");
    }

    @Test void rollbackStatusesWithoutProjectionSkipsAllEntries()throws Exception {
        // run.summary 无 projectedItemIds → projected 集合空 → 全部条目 matchId=null 跳过
        String marker=repo.commitAgentFinish(path);
        var scoped=new AiMigrationRunView(runId,project,task,null,revision,"SUCCEEDED",Map.of(),1,1,0,0,null,null,null,null,null);
        List<MigrationStatusWriter.StatusEntry> result=org.springframework.test.util.ReflectionTestUtils
                .invokeMethod(service,"rollbackStatuses",scoped,path,base,marker);
        assertThat(result).isEmpty();
    }


    @Test void rollbackKeepsAmbiguousPathsPendingAndRecognizesUnchangedSource() throws Exception {
        String marker = repo.commitAgentFinish(path);
        var paths = List.of(" ", "/absolute.c", "C:\\src\\a.c", "../outside.c", "src/..", "src/../untouched.c");
        var items = new java.util.ArrayList<Map<String,Object>>();
        var ids = new java.util.ArrayList<String>();
        for (String file : paths) {
            String id = "item-" + ids.size();
            ids.add(id);
            items.add(Map.of("originalSnapshot", Map.of("id", id, "filePath", file)));
        }
        items.add(Map.of("originalSnapshot", "invalid"));
        when(runs.reportItemsFor(report)).thenReturn(items);
        var scoped = new AiMigrationRunView(runId, project, task, null, revision, "SUCCEEDED",
                Map.of("projectedItemIds", ids), 1, 1, 0, 0, null, null, null, null, null);
        List<MigrationStatusWriter.StatusEntry> result = org.springframework.test.util.ReflectionTestUtils
                .invokeMethod(service, "rollbackStatuses", scoped, path, base, marker);
        assertThat(result).extracting(MigrationStatusWriter.StatusEntry::itemId).containsExactlyElementsOf(ids);
        assertThat(result).extracting(MigrationStatusWriter.StatusEntry::state).containsExactly(
                "MIGRATION_PENDING", "MIGRATION_PENDING", "MIGRATION_PENDING",
                "MIGRATION_PENDING", "MIGRATION_PENDING", "NOT_MIGRATED");
    }

    @Test void rollbackStatusesToleratesInvalidPathCharacters()throws Exception {
        // rollbackPath 的 InvalidPathException catch 分支：含 NUL/非法字符的 filePath 归一化失败 → null → MIGRATION_PENDING
        String marker=repo.commitAgentFinish(path);
        var items=new java.util.ArrayList<java.util.Map<String,Object>>();
        items.add(Map.of("originalSnapshot",Map.of("filePath","bad\u0000path.c","evidence",Map.of("scannerFindingId","finding:bad"))));
        when(runs.reportItemsFor(report)).thenReturn(items);
        var scoped=new AiMigrationRunView(runId,project,task,null,revision,"SUCCEEDED",
                Map.of("projectedItemIds",List.of("finding:bad")),1,1,0,0,null,null,null,null,null);
        List<MigrationStatusWriter.StatusEntry> result=org.springframework.test.util.ReflectionTestUtils
                .invokeMethod(service,"rollbackStatuses",scoped,path,base,marker);
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().state()).isEqualTo("MIGRATION_PENDING");
    }
}
