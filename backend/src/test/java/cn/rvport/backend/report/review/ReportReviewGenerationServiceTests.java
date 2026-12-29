package cn.rvport.backend.report.review;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.agentruntime.AgentModelRuntimeConfig;
import cn.rvport.backend.codexprovider.*;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.jooq.tables.records.*;
import cn.rvport.backend.modelprofile.*;
import cn.rvport.backend.project.ProjectAccessService;
import cn.rvport.backend.report.*;
import cn.rvport.backend.source.*;
import cn.rvport.backend.task.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class ReportReviewGenerationServiceTests {
    final UUID project=UUID.randomUUID(),source=UUID.randomUUID(),actor=UUID.randomUUID(),task=UUID.randomUUID();
    final ProjectAccessService access=mock(ProjectAccessService.class);
    final ReportInputSelectionPolicy policy=mock(ReportInputSelectionPolicy.class);
    final ReviewWorkspaceRepository reviews=mock(ReviewWorkspaceRepository.class);
    final SourceRepository sources=mock(SourceRepository.class);
    final ReportSourceSnapshotService sourceSnapshots=mock(ReportSourceSnapshotService.class);
    final ModelProfileService models=mock(ModelProfileService.class);
    final TaskService tasks=mock(TaskService.class);
    final ReportRepository reports=mock(ReportRepository.class);
    final ObjectMapper mapper=new ObjectMapper().findAndRegisterModules();
    final PlatformTransactionManager transaction=mock(PlatformTransactionManager.class);
    final cn.rvport.backend.worker.ReportWorkerCapabilityService capabilities=mock(cn.rvport.backend.worker.ReportWorkerCapabilityService.class);
    final cn.rvport.backend.source.baseline.SourceBaselineEligibility sourceBaseline=mock(cn.rvport.backend.source.baseline.SourceBaselineEligibility.class);
    final cn.rvport.backend.source.baseline.SourceWorkspaceQueryService sourceWorkspaces=mock(cn.rvport.backend.source.baseline.SourceWorkspaceQueryService.class);
    final ReportReviewGenerationService service=new ReportReviewGenerationService(access,policy,reviews,sources,sourceSnapshots,
            new ReviewSnapshotFactory(mapper),models,tasks,reports,mapper,transaction,capabilities,sourceBaseline,sourceWorkspaces);
    final ReportInputSelectionPolicy.Selection selection=new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of(
            new ReportInputSelectionPolicy.Source("KB_FINDING",UUID.randomUUID(),"SUCCEEDED",null,null,Map.of(),List.of(),List.of())));
    @BeforeEach void setup() {
        when(sourceWorkspaces.facts(eq(project),any())).thenReturn(Map.of("state","READY","baselineRevisionId",source));
        when(policy.current(project)).thenReturn(selection);
        when(sourceBaseline.readiness(project,source)).thenReturn(new cn.rvport.backend.workflow.StagePrerequisiteResponse("SOURCE_BASELINE",cn.rvport.backend.workflow.StagePrerequisiteStatus.SATISFIED,source,null,Map.of()));
        when(transaction.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(sources.findById(source)).thenReturn(Optional.of(new SourceRevisionView(source,project,SourceRevisionType.ARCHIVE,
                "v1",null,null,null,null,null,null,null,true,actor,null)));
        when(sourceSnapshots.prepare(any())).thenReturn(new ReportSourceSnapshotService.Manifest(source,"digest",List.of(),null));
        when(tasks.create(any())).thenReturn(new TaskResponse(task,project,"REPORT_GENERATE",TaskStatus.PENDING,0,null,null,null,null,null,null,null,Map.of()));
    }
    @Test void readinessSeparatesConfigurationFromActualInputExecutionAndRechecksBeforeQueue() {
        var config=config();when(models.resolveAgentForStage(ModelProfileStage.REPORT_AI_REVIEW,actor)).thenReturn(config);
        when(capabilities.current(config.runtime(),false)).thenReturn(Map.of("status","NOT_REQUIRED","executionRequired",false));
        assertThat(service.readiness(project,source,actor,false)).containsEntry("canGenerateAi",true).containsEntry("aiConfigurationReady",true);
        service.create(project,request(ReportMode.AI_ENHANCED),"empty",actor,false);
        verify(capabilities,times(2)).current(config.runtime(),false);
        var finding=Map.<String,Object>of("sourceType","KB_FINDING","sourceRunId",UUID.randomUUID(),"sourceRefId",UUID.randomUUID(),"title","问题","evidence",Map.of("reason","contract-evidence-only"));
        var selected=new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of(new ReportInputSelectionPolicy.Source(
                "KB_FINDING",UUID.randomUUID(),"SUCCEEDED",null,null,Map.of(),List.of(finding),List.of(finding))));
        when(policy.current(project)).thenReturn(selected);
        when(capabilities.current(config.runtime(),true)).thenReturn(Map.of("status","UNAVAILABLE","executionRequired",true));
        var blocked=service.readiness(project,source,actor,false);
        assertThat(blocked).containsEntry("canGenerateStandard",true).containsEntry("canGenerateAi",false)
                .containsEntry("aiConfigurationReady",true).containsEntry("recommendedMode","STANDARD");
        assertThat((List<?>)blocked.get("aiBlockers")).hasSize(1);
        code("REPORT_AI_SANDBOX_UNAVAILABLE",()->service.create(project,request(ReportMode.AI_ENHANCED),"blocked",actor,false));
        verify(tasks,times(1)).create(any());verify(transaction).rollback(any());
        when(capabilities.current(config.runtime(),true)).thenReturn(Map.of("status","UNKNOWN","executionRequired",true));
        var unknown=service.readiness(project,source,actor,false);
        assertThat(unknown).containsEntry("canGenerateAi",true);assertThat((List<?>)unknown.get("aiWarnings")).hasSize(1);
        var query=new ReviewItemQuery(1,10,null,null,null,null,null,null,null,"contract-evidence-only",null,null);
        assertThat(service.preview(project,source,query,actor,false).total()).isEqualTo(1);
    }
    @Test void knownItemBudgetBlocksOnlyAiBeforeSourceIoOrTaskCreation() {
        var configured=config();when(models.resolveAgentForStage(ModelProfileStage.REPORT_AI_REVIEW,actor)).thenReturn(configured);
        when(capabilities.current(any(),anyBoolean())).thenReturn(Map.of("status","AVAILABLE"));
        var candidates=new ArrayList<Map<String,Object>>();
        for(int i=0;i<2;i++)candidates.add(Map.of("sourceType","KB_FINDING","sourceRunId",UUID.randomUUID(),"sourceRefId",UUID.randomUUID(),
                "title","问题"+i,"evidence",Map.of("reason","evidence"+i)));
        when(policy.current(project)).thenReturn(new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of(
                new ReportInputSelectionPolicy.Source("KB_FINDING",UUID.randomUUID(),"SUCCEEDED",null,null,Map.of(),candidates,candidates))));
        var limited=new ReportReviewGenerationService(access,policy,reviews,sources,sourceSnapshots,new ReviewSnapshotFactory(mapper),models,
                tasks,reports,mapper,transaction,capabilities,sourceBaseline,sourceWorkspaces,new ReportAiBudget(1,65536,65536,1,1L<<30,32L<<20,7200,false,0));
        var readiness=limited.readiness(project,source,actor,false);
        assertThat(readiness).containsEntry("canGenerateAi",false).containsEntry("canGenerateStandard",true);
        var limits=(ReportAiBudget)((Map<?,?>)readiness.get("inputBudget")).get("limits");
        assertThat(limits.batchingEnabled()).isFalse();
        assertThat(limits.maxBatchItems()).isOne();
        assertThat(limits.maxBatchInputBytes()).isZero();
        code("REPORT_AI_REVIEW_INPUT_TOO_LARGE",()->limited.create(project,request(ReportMode.AI_ENHANCED),"over-budget",actor,false));
        verify(sourceSnapshots,never()).prepare(any());verifyNoInteractions(tasks,reports);
        limited.create(project,request(ReportMode.STANDARD),"standard",actor,false);verify(tasks).create(any());
    }
    @Test void standardZeroFindingsDoesNotRequireModelAndPersistsTriggerIdentityAndManifest() {
        var response=service.create(project,request(ReportMode.STANDARD),"key",actor,false);
        assertThat(response).containsEntry("id",task.toString()).containsKey("reportId");
        var command=ArgumentCaptor.forClass(TaskCreateCommand.class); verify(tasks).create(command.capture());
        assertThat(command.getValue().createdBy()).isEqualTo(actor);
        assertThat(command.getValue().inputSnapshot().get("configurationUserId")).isEqualTo(actor);
        assertThat(command.getValue().inputSnapshot().get("modelExecution")).isNull();
        verify(reviews).createRun(any(),argThat(m->m.mode()==ReportMode.STANDARD && m.items().isEmpty() && m.source().sourceDigest().equals("digest")),eq(actor),isNull());
        verifyNoInteractions(models); verify(transaction).commit(any());
    }
    @Test void automaticAiUsesFrozenSelectionInsteadOfCurrentStageBindingAndRegistersAtomically() {
        var config=config();var frozen=ModelExecutionSelection.from(actor,config);
        when(models.resolveExecution(actor,project,frozen.modelProfileId(),frozen.agentRuntimeId())).thenReturn(config);
        var callback=mock(ReportReviewGenerationService.AutomaticGeneration.class);
        when(callback.modelSelection()).thenReturn(frozen);
        var result=service.create(project,request(ReportMode.AI_ENHANCED),"chain",actor,false,callback);
        verify(models,never()).resolveAgentForStage(any(),any());
        verify(callback).validate(selection,frozen);
        verify(callback).registered(task,UUID.fromString(result.get("reportId").toString()));
        verify(reviews).createRun(any(),any(),eq(actor),eq(frozen));
        verify(transaction).commit(any());
    }
    @Test void automaticAiRejectsAbsentOrForeignFrozenActorBeforeQueue() {
        var callback=mock(ReportReviewGenerationService.AutomaticGeneration.class);
        assertThatThrownBy(()->service.create(project,request(ReportMode.AI_ENHANCED),"chain-missing",actor,false,callback))
                .isInstanceOf(ApiException.class);
        var config=config();var foreign=ModelExecutionSelection.from(UUID.randomUUID(),config);
        when(callback.modelSelection()).thenReturn(foreign);
        assertThatThrownBy(()->service.create(project,request(ReportMode.AI_ENHANCED),"chain-foreign",actor,false,callback))
                .isInstanceOf(ApiException.class);
        verifyNoInteractions(tasks);verify(models,never()).resolveExecution(any(),any(),any(),any());
    }
    @Test void pendingBaselineBlocksBothModesAndPreviewBeforeSourceIoButKeepsConfigurationFact() {
        when(models.resolveAgentForStage(ModelProfileStage.REPORT_AI_REVIEW,actor)).thenReturn(config());
        when(sourceBaseline.readiness(project,source)).thenReturn(new cn.rvport.backend.workflow.StagePrerequisiteResponse("SOURCE_BASELINE",
                cn.rvport.backend.workflow.StagePrerequisiteStatus.UNAVAILABLE,source,"SOURCE_BASELINE_PENDING",Map.of()));
        var readiness=service.readiness(project,source,actor,false);
        assertThat(readiness).containsEntry("canGenerateStandard",false).containsEntry("canGenerateAi",false).containsEntry("aiConfigurationReady",true);
        when(sourceBaseline.requireReady(project,source)).thenThrow(cn.rvport.backend.source.baseline.SourceWorkspace.conflict("SOURCE_BASELINE_PENDING"));
        for(var mode:ReportMode.values())code("SOURCE_BASELINE_PENDING",()->service.create(project,request(mode),mode.name(),actor,false));
        code("SOURCE_BASELINE_PENDING",()->service.preview(project,source,new ReviewItemQuery(1,10,null,null,null,null,null,null,null,null,null,null),actor,false));
        verifyNoInteractions(sourceSnapshots,tasks);
    }
    @Test void aiUsesOnlyTriggersPersonalAgentAndModelEvenForAdmin() {
        var config=config(); when(models.resolveAgentForStage(ModelProfileStage.REPORT_AI_REVIEW,actor)).thenReturn(config);
        service.create(project,request(ReportMode.AI_ENHANCED),"key",actor,true);
        verify(access).requireProjectAccess(project,actor,true);
        verify(models).resolveAgentForStage(ModelProfileStage.REPORT_AI_REVIEW,actor);
        var fixed=ModelExecutionSelection.from(actor,config);
        verify(reviews).createRun(any(),any(),eq(actor),eq(fixed));
        var command=ArgumentCaptor.forClass(TaskCreateCommand.class);
        verify(tasks).create(command.capture());
        var workerInput=mapper.convertValue(command.getValue().inputSnapshot(),ReportGenerateInput.class);
        assertThat(workerInput.configurationUserId()).isEqualTo(actor);
        assertThat(workerInput.modelExecution()).isEqualTo(fixed);
    }
    @Test void unavailableAiNeverFallsBackAndInvalidRequestsNeverQueue() {
        code("REPORT_AI_MODEL_NOT_CONFIGURED",()->service.create(project,request(ReportMode.AI_ENHANCED),"key",actor,false));
        verify(tasks,never()).create(any());
        for(var body:Arrays.asList(null,new ReportGenerateRequest(source),new ReportGenerateRequest(source,ReportMode.STANDARD,"",null,null)))
            code("REPORT_REQUEST_INVALID",()->service.create(project,body,"key",actor,false));
        code("REPORT_REQUEST_INVALID",()->service.create(project,request(ReportMode.STANDARD)," ",actor,false));
        assertThatThrownBy(()->service.create(project,null,"key",actor,false)).isInstanceOfSatisfying(ApiException.class,
                error->assertThat(error.details()).containsEntry("messageEn","Invalid report request parameters"));
    }
    @Test void callerCannotOverrideThePersonalBindingEvenWithLenientMapper() {
        var httpMapper=mapper.copy().disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        for(String forbidden:List.of("configurationUserId","ownerUserId","modelExecution","agentRuntimeId","modelProfileId","apiKey","baseUrl")) {
            assertThatThrownBy(()->httpMapper.readValue("{\"mode\":\"AI_ENHANCED\",\""+forbidden+"\":\"override\"}",ReportGenerateRequest.class))
                    .hasRootCauseMessage("REPORT_REQUEST_INVALID");
        }
    }

    @Test void authorizationRunsBeforeReplayAndDoesNotExposeSavedResponses() {
        doThrow(new ApiException(HttpStatus.NOT_FOUND,"PROJECT_NOT_FOUND","项目不存在")).when(access).requireProjectAccess(project,actor,false);
        code("PROJECT_NOT_FOUND",()->service.create(project,request(ReportMode.STANDARD),"key",actor,false));
        verifyNoInteractions(reviews,policy,sourceSnapshots,models,tasks);
    }
    @Test void idempotencyReplaysOriginalTaskAndRejectsDifferentPayload() throws Exception {
        var body=request(ReportMode.STANDARD);
        String hash=SourceSelection.hash(mapper.writeValueAsBytes(body));
        Map<String,Object> original=Map.of("id",task,"reportId",UUID.randomUUID());
        when(reviews.replay(actor,project,"GENERATE","key")).thenReturn(Optional.of(Map.of("requestHash",hash,"response",original)));
        assertThat(service.create(project,body,"key",actor,false)).isEqualTo(original);
        code("IDEMPOTENCY_KEY_REUSED",()->service.create(project,request(ReportMode.AI_ENHANCED),"key",actor,false));
        verifyNoInteractions(policy,sourceSnapshots,tasks);
    }
    @Test void rejectsSourceTokenNoAnalysisAndPreQueueContextChanges() {
        when(policy.current(project)).thenReturn(new ReportInputSelectionPolicy.Selection(project,null,"ctx",List.of()));
        code("REPORT_SOURCE_REQUIRED",()->service.create(project,request(ReportMode.STANDARD),"key",actor,false));
        when(policy.current(project)).thenReturn(selection);
        code("REPORT_CONTEXT_CHANGED",()->service.create(project,new ReportGenerateRequest(UUID.randomUUID(),ReportMode.STANDARD,"ctx",null,null),"key",actor,false));
        code("REPORT_SELECTION_CHANGED",()->service.create(project,new ReportGenerateRequest(source,ReportMode.STANDARD,"old",null,null),"key",actor,false));
        var empty=new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of());
        when(policy.current(project)).thenReturn(empty);
        code("REPORT_ANALYSIS_NOT_READY",()->service.create(project,request(ReportMode.STANDARD),"key",actor,false));
        when(policy.current(project)).thenReturn(selection,new ReportInputSelectionPolicy.Selection(project,source,"changed",selection.sources()));
        code("REPORT_SELECTION_CHANGED",()->service.create(project,request(ReportMode.STANDARD),"key",actor,false));
        verify(tasks,never()).create(any());
    }
    @Test void malformedGenerationRequestsCannotReplaceTheDraft() {
        for (String key : Arrays.asList(null,"x".repeat(201)))
            code("REPORT_REQUEST_INVALID",()->service.create(project,request(ReportMode.STANDARD),key,actor,false));
        code("REPORT_REQUEST_INVALID",()->service.create(project,new ReportGenerateRequest(source,ReportMode.AI_ENHANCED,null,null,null),"key",actor,false));
        code("REPORT_REQUEST_INVALID",()->service.create(project,new ReportGenerateRequest(source,ReportMode.STANDARD,"ctx",null,0L),"key",actor,false));
        verifyNoInteractions(tasks);
    }
    @Test void replayAppearingUnderTheProjectLockReturnsTheFirstGeneration() throws Exception {
        var body = request(ReportMode.STANDARD);
        String hash = SourceSelection.hash(mapper.writeValueAsBytes(body));
        var result = Map.of("id",task);
        when(reviews.replay(actor,project,"GENERATE","key")).thenReturn(Optional.empty(),Optional.of(Map.of("requestHash",hash,"response",result)));
        assertThat(service.create(project,body,"key",actor,false)).isEqualTo(result);
        verify(reviews).lockProject(project);
        verifyNoInteractions(tasks);
    }
    @Test void regenerationCapturesReviewRevisionIncludingConfirmationAndDetectsBaseConflicts() {
        UUID base=UUID.randomUUID();
        when(reviews.currentReport(project)).thenReturn(Optional.of(base));
        var draft=new ReviewWorkspaceRepository.Draft(base,project,source,"ctx","CURRENT",5,8,true,UUID.randomUUID(),null);
        when(reviews.draft(base)).thenReturn(Optional.of(draft));
        code("REPORT_REVIEW_BASE_CHANGED",()->service.create(project,request(ReportMode.STANDARD),"key",actor,false));
        code("REPORT_DRAFT_CONFLICT",()->service.create(project,new ReportGenerateRequest(source,ReportMode.STANDARD,"ctx",base,4L),"key",actor,false));
        service.create(project,new ReportGenerateRequest(source,ReportMode.STANDARD,"ctx",base,5L),"key",actor,false);
        verify(reviews).createRun(any(),argThat(m->m.baseReportId().equals(base) && m.baseReviewRevision()==8L),eq(actor),isNull());
    }
    @Test void projectAllowsOnlyOneActiveGenerationAndReadinessSeparatesModeEligibility() {
        when(reviews.activeGeneration(project)).thenReturn(true);
        code("REPORT_GENERATION_IN_PROGRESS",()->service.create(project,request(ReportMode.STANDARD),"key",actor,false));
        var ready=service.readiness(project,null,actor,false);
        assertThat(ready).containsEntry("canGenerate",true).containsEntry("canGenerateAi",false).containsEntry("recommendedMode","STANDARD");
        when(models.resolveAgentForStage(ModelProfileStage.REPORT_AI_REVIEW,actor)).thenReturn(config());
        assertThat(service.readiness(project,source,actor,false)).containsEntry("recommendedMode","AI_ENHANCED").containsEntry("canGenerateAi",true);
        code("REPORT_CONTEXT_CHANGED",()->service.readiness(project,UUID.randomUUID(),actor,false));
    }
    @Test void aDifferentRevisionStartsWithoutBorrowingThePreviousConfirmation() {
        UUID old = UUID.randomUUID();
        when(reviews.currentReport(project)).thenReturn(Optional.of(old));
        when(reviews.draft(old)).thenReturn(Optional.of(new ReviewWorkspaceRepository.Draft(
                old,project,UUID.randomUUID(),"old","CURRENT",5,8,true,UUID.randomUUID(),null)));
        assertThat(service.latest(project,source,actor,false)).containsEntry("regenerationBaseReportId",null)
                .containsEntry("currentReportId",null);
        assertThat(service.create(project,request(ReportMode.STANDARD),"new-revision",actor,false)).containsKey("reportId");
        verify(reviews,never()).inheritanceItems(old);
    }

    @Test void regenerationPreviewSkipsOnlyReliablyInheritedHumanExclusions() {
        var base = UUID.randomUUID();
        var run = UUID.randomUUID();
        var first = Map.<String,Object>of("sourceType","KB_FINDING","sourceRunId",run,"sourceRefId",UUID.randomUUID(),"fingerprint","left");
        var second = Map.<String,Object>of("sourceType","KB_FINDING","sourceRunId",run,"sourceRefId",UUID.randomUUID(),"fingerprint","right");
        var facts = List.of(first,second);
        var selected = new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of(
                new ReportInputSelectionPolicy.Source("KB_FINDING",run,"SUCCEEDED","v1",null,Map.of(),facts,facts)));
        var fixed = new ReportSourceSnapshotService.Manifest(source,"digest",List.of(),null);
        var snapshots = new ReviewSnapshotFactory(mapper).create(selected,fixed,actor,null,List.of());
        var previous = snapshots.stream().map(i -> {
            boolean excluded = i.sourceRefId().equals(first.get("sourceRefId"));
            return Map.<String,Object>of("id",i.id(),"origin","SCANNER","identityHash",i.identityHash(),"evidenceHash",i.evidenceHash(),
                    "hasManualDecision",excluded,"reviewState",excluded?"EXCLUDED":"TO_FIX");
        }).toList();
        when(policy.current(project)).thenReturn(selected);
        when(reviews.currentReport(project)).thenReturn(Optional.of(base));
        when(reviews.draft(base)).thenReturn(Optional.of(new ReviewWorkspaceRepository.Draft(base,project,source,"ctx","CURRENT",1,1,true,null,null)));
        when(sourceSnapshots.existing(source)).thenReturn(fixed);
        when(reviews.inheritanceItems(base)).thenReturn(previous);
        var query = new ReviewItemQuery(1,10,null,null,null,null,null,null,null,null,null,null);
        var preview = service.preview(project,source,query,actor,false).items();
        assertThat(preview).hasSize(2);
        assertThat(preview).filteredOn(row->row.get("id").equals(first.get("sourceRefId"))).singleElement()
                .satisfies(row->assertThat(row).containsEntry("aiIncluded",false).containsEntry("inheritedExcluded",true));
        assertThat(preview).filteredOn(row->row.get("id").equals(second.get("sourceRefId"))).singleElement()
                .satisfies(row->assertThat(row).containsEntry("aiIncluded",true).containsEntry("inheritedExcluded",false));
        var ready = service.readiness(project,source,actor,false);
        var sources = (List<?>)ready.get("sources");
        assertThat(((Map<?,?>)sources.getFirst()).get("aiInputCount")).isEqualTo(1L);
        code("REPORT_CONTEXT_CHANGED",()->service.preview(project,UUID.randomUUID(),query,actor,false));
    }
    @Test void publishedReportCanBeReadWithoutPersonalStageOrModelAccess() {
        UUID reportId=UUID.randomUUID(), failedId=UUID.randomUUID(), viewer=UUID.randomUUID();
        when(reviews.currentReport(project)).thenReturn(Optional.of(reportId));
        when(reviews.draft(reportId)).thenReturn(Optional.of(new ReviewWorkspaceRepository.Draft(
                reportId,project,source,"ctx","CURRENT",5,8,true,null,null)));
        when(reviews.latestGeneration(project)).thenReturn(Optional.of(failedId));
        when(reviews.runSummary(reportId)).thenReturn(Optional.of(Map.of("status","SUCCEEDED")));
        when(reviews.runSummary(failedId)).thenReturn(Optional.of(Map.of("status","FAILED")));
        assertThat(service.latest(project,source,viewer,false))
                .containsEntry("currentReport",Map.of("status","SUCCEEDED"))
                .containsEntry("latestGeneration",Map.of("status","FAILED"));
        verify(access).requireProjectAccess(project,viewer,false);
        code("REPORT_CONTEXT_CHANGED",()->service.latest(project,UUID.randomUUID(),viewer,false));
        verifyNoInteractions(models,sourceSnapshots,tasks);
    }

    @Test void editingBlocksGenerationButKeepsValidReportUntilActualSourceOrContextChanges() {
        UUID report=UUID.randomUUID();
        when(sourceSnapshots.existing(source)).thenReturn(new ReportSourceSnapshotService.Manifest(source,"digest",List.of(),null));
        when(reviews.currentReport(project)).thenReturn(Optional.of(report));
        when(reviews.draft(report)).thenReturn(Optional.of(new ReviewWorkspaceRepository.Draft(report,project,source,"ctx","CURRENT",5,8,true,null,null)));
        when(reviews.runSummary(report)).thenReturn(Optional.of(Map.of("status","SUCCEEDED","reportId",report)));
        var workspace=Map.<String,Object>of("state","EDITING","headCommit","a","baselineCommit","a","baselineRevisionId",source);
        when(sourceWorkspaces.facts(eq(project),any())).thenReturn(workspace);
        when(sourceBaseline.readiness(project,source)).thenReturn(new cn.rvport.backend.workflow.StagePrerequisiteResponse("SOURCE_BASELINE",
                cn.rvport.backend.workflow.StagePrerequisiteStatus.UNAVAILABLE,source,"SOURCE_WORKSPACE_EDITING",Map.of()));
        assertThat(service.readiness(project,source,actor,false)).containsEntry("canGenerate",false).containsEntry("currentReportId",report)
                .containsEntry("regenerationBaseReportId",report).containsEntry("sourceWorkspace",workspace);
        assertThat(service.latest(project,source,actor,false)).containsEntry("currentReportId",report);
        doThrow(cn.rvport.backend.source.baseline.SourceWorkspace.conflict("SOURCE_WORKSPACE_EDITING")).when(sourceBaseline).requireReady(project,source);
        code("SOURCE_WORKSPACE_EDITING",()->service.create(project,request(ReportMode.STANDARD),"editing",actor,false));
        verifyNoInteractions(tasks);
        for(var blocked:List.of(Map.<String,Object>of("state","BASELINE_PENDING","baselineRevisionId",source),
                Map.<String,Object>of("state","RECOVERY_REQUIRED","baselineRevisionId",source),
                Map.<String,Object>of("state","EDITING","headCommit","b","baselineCommit","a","baselineRevisionId",source),
                Map.<String,Object>of("state","READY","baselineRevisionId",UUID.randomUUID()))) {
            when(sourceWorkspaces.facts(eq(project),any())).thenReturn(blocked);
            assertThat(service.latest(project,source,actor,false)).containsEntry("currentReportId",null).containsEntry("regenerationBaseReportId",report);
        }
        when(sourceWorkspaces.facts(eq(project),any())).thenReturn(workspace);
        when(policy.current(project)).thenReturn(new ReportInputSelectionPolicy.Selection(project,source,"changed",selection.sources()));
        assertThat(service.latest(project,source,actor,false)).containsEntry("currentReportId",null);
    }

    AgentModelRuntimeConfig config() {
        var runtime=new AgentRuntimesRecord(); runtime.setId(UUID.randomUUID()); runtime.setExecutablePath("agent"); runtime.setEnabled(true); runtime.setAgentType("CODEX");
        var profile=new ModelProfilesRecord(); profile.setId(UUID.randomUUID()); profile.setOwnerUserId(actor); profile.setEnabled(true);
        return new AgentModelRuntimeConfig(runtime,profile,new CodexProviderResolvedConfig(true,"agent",CodexProviderType.OPENAI_COMPATIBLE,
                "http://fake.invalid","test",CodexProviderWireApi.CHAT,"fake",60,60));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"disabled","missing-key","missing-model","missing-url","missing-runtime","missing-executable"})
    void unusablePersonalBindingsCannotGenerateAutomaticDispositions(String missing) {
        var original = config();
        var model = original.model();
        var invalid = new CodexProviderResolvedConfig(!missing.equals("disabled"),model.executablePath(),model.modelProviderType(),
                missing.equals("missing-url")?null:model.baseUrl(),missing.equals("missing-model")?" ":model.model(),
                model.wireApi(),missing.equals("missing-key")?null:model.apiKey(),60,60);
        var runtime = missing.equals("missing-runtime")?null:original.runtime();
        if (missing.equals("missing-executable")) runtime.setExecutablePath("");
        when(models.resolveAgentForStage(ModelProfileStage.REPORT_AI_REVIEW,actor))
                .thenReturn(new AgentModelRuntimeConfig(runtime,original.modelProfile(),invalid));
        code("REPORT_AI_MODEL_NOT_CONFIGURED",()->service.create(project,request(ReportMode.AI_ENHANCED),"key",actor,false));
        verifyNoInteractions(tasks);
    }
    ReportGenerateRequest request(ReportMode mode) { return new ReportGenerateRequest(source,mode,"ctx",null,null); }
    void code(String code,Runnable action) { assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code()).isEqualTo(code)); }

    @Test void executorChainRuntimeBypassesWorkerSandboxBlock() {
        // AI_ENHANCED 走执行器链（OPENCODE）时 worker 沙箱 UNAVAILABLE 不阻塞 AI 生成
        var opencodeConfig=config(); // agentType=CODEX 时被沙箱链阻塞，改用 OPENCODE 构造
        var openRuntime=new AgentRuntimesRecord(); openRuntime.setId(UUID.randomUUID()); openRuntime.setExecutablePath("agent"); openRuntime.setEnabled(true); openRuntime.setAgentType("OPENCODE");
        var profile=new ModelProfilesRecord(); profile.setId(UUID.randomUUID()); profile.setOwnerUserId(actor); profile.setEnabled(true);
        var openConfig=new AgentModelRuntimeConfig(openRuntime,profile,new CodexProviderResolvedConfig(true,"opencode",CodexProviderType.OPENAI_COMPATIBLE,
                "http://fake.invalid","test",CodexProviderWireApi.CHAT,"fake",60,60));
        when(models.resolveAgentForStage(ModelProfileStage.REPORT_AI_REVIEW,actor)).thenReturn(openConfig);
        var ownFinding=Map.<String,Object>of("sourceType","KB_FINDING","sourceRunId",UUID.randomUUID(),"sourceRefId",UUID.randomUUID(),"title","问题");
        var selected=new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of(new ReportInputSelectionPolicy.Source(
                "KB_FINDING",UUID.randomUUID(),"SUCCEEDED",null,null,Map.of(),List.of(ownFinding),List.of(ownFinding))));
        when(policy.current(project)).thenReturn(selected);
        when(capabilities.current(openConfig.runtime(),true)).thenReturn(Map.of("status","UNAVAILABLE","executionRequired",true));
        var blocked=service.readiness(project,source,actor,false);
        assertThat(blocked).containsEntry("canGenerateAi",true).containsEntry("recommendedMode","AI_ENHANCED");
        assertThat((List<?>)blocked.get("aiBlockers")).isNullOrEmpty();
    }
}
