package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.rvport.backend.archive.ArchiveCandidateRegistrar;
import cn.rvport.backend.artifact.StoredArtifactOwnerType;
import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.artifact.StoredArtifactView;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.kb.FindingView;
import cn.rvport.backend.kb.KbScanRepository;
import cn.rvport.backend.modelprofile.ModelExecutionSelection;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.source.SourceRevisionView;
import cn.rvport.backend.task.TaskErrorCode;
import cn.rvport.backend.task.TaskExecutionException;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.task.TaskView;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AiMigrationRuntimeServiceTests {
    private AiMigrationRuntimeService wired(cn.rvport.backend.source.baseline.SourceAiPublicationService publication) {
        return new AiMigrationRuntimeService(repository,kbScanRepository,sourceRepository,reportSource,statusWriter,agentRuntime,
                storedArtifactService,archiveCandidateRegistrar,mapper,fixedSources,publication);
    }
    @Test void publishedReportProjectionIsStagedBeforeSuccessAndAppliedBeforeArchive()throws Exception {
        UUID report=UUID.randomUUID();var request=new AiMigrationInput(project,runId,scanRun,revision,report,"ctx",selection,Map.of());
        var publication=mock(cn.rvport.backend.source.baseline.SourceAiPublicationService.class);
        var result=new AiMigrationAgentRuntime.Executed(executedResult(),new byte[0]);
        when(publication.resume(request,context)).thenReturn(Optional.of(result));
        var receipt=Map.<String,Object>of("status","PUBLISHED","commit","b".repeat(40));when(publication.publish(request,context)).thenReturn(receipt);
        wired(publication).migrate(request,context);
        var order=org.mockito.Mockito.inOrder(publication,statusWriter,repository,archiveCandidateRegistrar);
        order.verify(publication).resume(request,context);order.verify(publication).publish(request,context);
        order.verify(statusWriter).stage(eq(report),eq(runId),eq(1L),eq(receipt),eq(revision),eq(List.of(
                new MigrationStatusWriter.StatusEntry("finding:a","MIGRATED"),new MigrationStatusWriter.StatusEntry("finding:b","MIGRATION_NO_WORK"),new MigrationStatusWriter.StatusEntry("finding:c","MIGRATION_PENDING"))));
        order.verify(repository).finish(eq(runId),eq("SUCCEEDED"),eq(3),eq(1),eq(1),eq(1),any());
        order.verify(statusWriter).apply(report,runId,1);order.verify(archiveCandidateRegistrar).registerAiMigration(any(),any(),any());
        org.mockito.Mockito.verifyNoInteractions(agentRuntime,reportSource);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"review-missing","review-changed","projection-missing","projection-changed"})
    void changedReviewOrMigrationProjectionCannotStartAgent(String scenario)throws Exception {
        UUID report=UUID.randomUUID();var values=new java.util.LinkedHashMap<String,Object>();
        values.put("reportReviewRevision",3L);values.put("reportMigrationProjectionVersion",4L);
        String field=scenario.startsWith("review")?"reportReviewRevision":"reportMigrationProjectionVersion";
        if(scenario.endsWith("missing"))values.remove(field);else values.put(field,100L);
        var request=new AiMigrationInput(project,runId,scanRun,revision,report,"ctx",selection,values);
        var publication=mock(cn.rvport.backend.source.baseline.SourceAiPublicationService.class);
        when(reportSource.requireUnchanged(project,report,"ctx")).thenReturn(new AiMigrationReportSource.ReportItems(report,"ctx",List.of(),3,4));
        assertThatThrownBy(()->wired(publication).migrate(request,context)).extracting("code").isEqualTo("AI_MIGRATION_REPORT_STALE");
        org.mockito.Mockito.verifyNoInteractions(agentRuntime,fixedSources);verify(publication,never()).begin(any(),any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"source-error","migration-error","io","abort-error"})
    void unvalidatedExecutionReleasesLeaseAndPreservesFailureClassification(String scenario)throws Exception {
        var publication=mock(cn.rvport.backend.source.baseline.SourceAiPublicationService.class);
        var session=new cn.rvport.backend.source.baseline.SourceRepairSession(UUID.randomUUID(),project,actor,taskId,UUID.randomUUID(),
                cn.rvport.backend.source.baseline.SourceRepairSession.Kind.AI_REPAIR,"a".repeat(40),2,1,
                cn.rvport.backend.source.baseline.SourceRepairSession.Status.ACTIVE,java.time.OffsetDateTime.now().plusMinutes(15),temporary.toString());
        when(publication.begin(input,context)).thenReturn(session);
        if(scenario.equals("source-error")||scenario.equals("migration-error")) {
            String code=scenario.equals("source-error")?"SOURCE_INPUT_SUPERSEDED":"AI_MIGRATION_REPORT_STALE";
            when(agentRuntime.run(any(),any(),any(),any(),any())).thenThrow(new ApiException(org.springframework.http.HttpStatus.CONFLICT,code,"fixture"));
            assertThatThrownBy(()->wired(publication).migrate(input,context)).extracting("code").isEqualTo(code);
        } else {
            when(agentRuntime.run(any(),any(),any(),any(),any())).thenThrow(new IOException("AI_MIGRATION_AGENT_FAILED"));
            if(scenario.equals("abort-error"))org.mockito.Mockito.doThrow(new IllegalStateException("retry cleanup")).when(publication).abort(session,context);
            assertThatThrownBy(()->wired(publication).migrate(input,context)).extracting("errorCode").isEqualTo(TaskErrorCode.HANDLER_FAILED);
        }
        verify(publication).abort(session,context);verify(publication,never()).checkpoint(any(),any(),any(),any());verify(publication,never()).publish(any(),any());
    }
    @Test void checkpointRecoveryIoAndRunIdentityCannotCallModel()throws Exception {
        var publication=mock(cn.rvport.backend.source.baseline.SourceAiPublicationService.class);
        when(publication.resume(input,context)).thenThrow(new IOException("SOURCE_COMMIT_UNAVAILABLE"));
        assertThatThrownBy(()->wired(publication).migrate(input,context)).isInstanceOf(TaskExecutionException.class);
        var wrong=new AiMigrationInput(project,UUID.randomUUID(),scanRun,revision,selection,Map.of());
        assertThatThrownBy(()->wired(publication).migrate(wrong,context)).extracting("errorCode").isEqualTo(TaskErrorCode.PROJECT_MISMATCH);
        org.mockito.Mockito.verifyNoInteractions(agentRuntime,fixedSources);
    }
    @Test void durableValidatedResultResumesPublicationWithoutCallingModelOrRevalidatingCurrentReport()throws Exception {
        var publication=mock(cn.rvport.backend.source.baseline.SourceAiPublicationService.class);
        var executed=new AiMigrationAgentRuntime.Executed(executedResult(),new byte[0]);
        when(publication.resume(input,context)).thenReturn(Optional.of(executed));
        when(publication.publish(input,context)).thenReturn(Map.of("status","PUBLISHED","commit","b".repeat(40)));
        var wired=new AiMigrationRuntimeService(repository,kbScanRepository,sourceRepository,reportSource,statusWriter,agentRuntime,
                storedArtifactService,archiveCandidateRegistrar,mapper,fixedSources,publication);
        wired.migrate(input,context);
        verify(publication).publish(input,context);
        org.mockito.Mockito.verifyNoInteractions(agentRuntime,fixedSources,reportSource);
        verify(repository).finish(eq(runId),eq("SUCCEEDED"),any(Integer.class),any(Integer.class),any(Integer.class),any(Integer.class),any());
    }
    @Test void freshExecutionCheckpointsBeforePublicationAndDoesNotAbortValidatedLease()throws Exception {
        var publication=mock(cn.rvport.backend.source.baseline.SourceAiPublicationService.class);
        var session=new cn.rvport.backend.source.baseline.SourceRepairSession(UUID.randomUUID(),project,actor,taskId,UUID.randomUUID(),
                cn.rvport.backend.source.baseline.SourceRepairSession.Kind.AI_REPAIR,"a".repeat(40),2,1,
                cn.rvport.backend.source.baseline.SourceRepairSession.Status.ACTIVE,java.time.OffsetDateTime.now().plusMinutes(15),temporary.toString());
        var executed=new AiMigrationAgentRuntime.Executed(executedResult(),new byte[0]);
        when(publication.resume(input,context)).thenReturn(Optional.empty());when(publication.begin(input,context)).thenReturn(session);
        when(agentRuntime.run(any(),any(),any(),eq(context),eq(runId))).thenReturn(executed);
        when(publication.publish(input,context)).thenReturn(Map.of("status","NO_CHANGES"));
        var wired=new AiMigrationRuntimeService(repository,kbScanRepository,sourceRepository,reportSource,statusWriter,agentRuntime,
                storedArtifactService,archiveCandidateRegistrar,mapper,fixedSources,publication);
        wired.migrate(input,context);
        var ordered=org.mockito.Mockito.inOrder(publication,agentRuntime);
        ordered.verify(publication).resume(input,context);ordered.verify(publication).begin(input,context);
        ordered.verify(agentRuntime).run(any(),any(),any(),eq(context),eq(runId));
        ordered.verify(publication).checkpoint(input,context,session,executed);ordered.verify(publication).publish(input,context);
        verify(publication,never()).abort(any(),any());
    }

    final UUID project = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();
    final UUID taskId = UUID.randomUUID();
    final UUID runId = UUID.randomUUID();
    final UUID scanRun = UUID.randomUUID();
    final UUID revision = UUID.randomUUID();
    final UUID profileId = UUID.randomUUID();
    final UUID runtimeId = UUID.randomUUID();

    final AiMigrationRepository repository = mock(AiMigrationRepository.class);
    final KbScanRepository kbScanRepository = mock(KbScanRepository.class);
    final SourceRepository sourceRepository = mock(SourceRepository.class);
    final AiMigrationAgentRuntime agentRuntime = mock(AiMigrationAgentRuntime.class);
    final StoredArtifactService storedArtifactService = mock(StoredArtifactService.class);
    final ArchiveCandidateRegistrar archiveCandidateRegistrar = mock(ArchiveCandidateRegistrar.class);
    final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    final AiMigrationReportSource reportSource = mock(AiMigrationReportSource.class);
    final MigrationStatusWriter statusWriter = mock(MigrationStatusWriter.class);
    final cn.rvport.backend.report.review.ReportSourceMaterializer fixedSources = mock(cn.rvport.backend.report.review.ReportSourceMaterializer.class);
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path temporary;
    final AiMigrationRuntimeService service = new AiMigrationRuntimeService(repository, kbScanRepository,
            sourceRepository, reportSource, statusWriter, agentRuntime, storedArtifactService,
            archiveCandidateRegistrar, mapper, fixedSources);
    final ModelExecutionSelection selection = new ModelExecutionSelection(actor, profileId, runtimeId);
    final TaskExecutionContext context = mock(TaskExecutionContext.class);
    final AiMigrationInput input = new AiMigrationInput(project, runId, scanRun, revision, selection, Map.of());

    @BeforeEach
    void setup() throws Exception {
        var task = new TaskView(taskId, project, "AI_MIGRATION", TaskStatus.RUNNING, 0, null, actor, null, null,
                null, null, 3600, null, null, 0);
        when(context.task()).thenReturn(task);
        when(repository.findByTaskId(taskId)).thenReturn(Optional.of(runView()));
        when(kbScanRepository.listAllFindingViews(scanRun)).thenReturn(List.of(
                finding("finding:a", "intrinsic_call"),
                finding("finding:b", "macro_invocation"),
                finding("finding:c", "compiler_flag")));
        when(sourceRepository.findById(revision)).thenReturn(Optional.of(revision()));
        when(fixedSources.prepare(any())).thenAnswer(call->{
            var root=java.nio.file.Files.createTempDirectory(temporary,"fixed-");
            return new cn.rvport.backend.report.review.ReportSourceMaterializer.Materialized(root,root.resolve("source"),"git:fixed");
        });
        doAnswer(invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(0)).get())
                .when(context).publish(any(java.util.function.Supplier.class));
        when(storedArtifactService.storeFile(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(artifact());
        when(storedArtifactService.storeImmutable(any(),any())).thenReturn(artifact());
    }

    @Test
    void rejectsProjectMismatch() {
        var foreign = new AiMigrationInput(UUID.randomUUID(), runId, scanRun, revision, selection, Map.of());
        assertThatThrownBy(() -> service.migrate(foreign, context))
                .hasMessageContaining("输入非法");
    }

    @Test
    void rejectsMissingFixedSourceWithoutFallingBackToMutableWorkingCopy() throws Exception {
        when(fixedSources.prepare(any())).thenThrow(new IOException("SOURCE_COMMIT_UNAVAILABLE"));
        assertThatThrownBy(() -> service.migrate(input, context))
                .hasMessageContaining("SOURCE_COMMIT_UNAVAILABLE");
        verify(agentRuntime,never()).run(any(),any(),any(),any(),any());
    }

    @Test
    void translatesRuntimeEmptyEntriesAndPropagatesTaskException() throws Exception {
        when(agentRuntime.run(any(), any(), any(), any(), any())).thenThrow(new IOException("AI_MIGRATION_NO_ENTRIES"));
        assertThatThrownBy(() -> service.migrate(input, context))
                .extracting("errorCode").isEqualTo(TaskErrorCode.AI_MIGRATION_NO_ENTRIES);
    }

    @Test
    void propagatesTaskLevelExceptions() throws Exception {
        when(agentRuntime.run(any(), any(), any(), any(), any()))
                .thenThrow(new TaskExecutionException(TaskErrorCode.INPUT_INVALID, "x", null));
        assertThatThrownBy(() -> service.migrate(input, context))
                .extracting("errorCode").isEqualTo(TaskErrorCode.INPUT_INVALID);
    }

    @Test
    void rejectsNullProjectIdInput() {
        var nullProject = new AiMigrationInput(null, runId, scanRun, revision, selection, null);
        assertThatThrownBy(() -> service.migrate(nullProject, context))
                .hasMessageContaining("输入非法");
    }

    @Test
    void restoresInterruptFlagWhenExecutionIsInterrupted() throws Exception {
        when(agentRuntime.run(any(), any(), any(), any(), any())).thenThrow(new InterruptedException());
        assertThatThrownBy(() -> service.migrate(input, context))
                .hasMessageContaining("被中断");
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        Thread.interrupted();
    }

    @Test
    void runsFullChainAdvancingStatusPersistingArtifactsAndRegisteringArchive() throws Exception {
        var executed = new AiMigrationAgentRuntime.Executed(executedResult(), "+ diff".getBytes());
        when(agentRuntime.run(any(), any(), eq(selection), eq(context), any())).thenReturn(executed);

        service.migrate(input, context);

        var fixedPath=org.mockito.ArgumentCaptor.forClass(java.nio.file.Path.class);
        verify(agentRuntime).run(any(),fixedPath.capture(),eq(selection),eq(context),eq(runId));
        assertThat(fixedPath.getValue().startsWith(temporary)).isTrue();
        assertThat(fixedPath.getValue()).isNotEqualTo(java.nio.file.Path.of("/tmp/working-copy"));
        assertThat(java.nio.file.Files.exists(fixedPath.getValue().getParent())).isFalse();

        verify(repository).markRunning(runId);
        verify(storedArtifactService).storeFile(eq(project), eq(taskId), eq(StoredArtifactOwnerType.AI_MIGRATION),
                eq(runId), eq("MIGRATION_DIFF"), any(), contains("diff"), any(), eq(".patch"), eq(context));
        verify(storedArtifactService).storeFile(eq(project), eq(taskId), eq(StoredArtifactOwnerType.AI_MIGRATION),
                eq(runId), eq("MIGRATION_RESULT"), any(), eq("application/json"), any(), eq(".json"), eq(context));
        verify(repository).finish(eq(runId), eq("SUCCEEDED"), eq(3), eq(1), eq(1), eq(1), any());
        verify(archiveCandidateRegistrar).registerAiMigration(any(), any(), any());
    }

    @Test void rejectsForeignProjectSourceIdentityMaterialization() throws Exception {
        when(sourceRepository.findById(revision)).thenReturn(Optional.of(new SourceRevisionView(revision,UUID.randomUUID(),
                cn.rvport.backend.source.SourceRevisionType.ARCHIVE,"v1",null,null,null,null,null,"/tmp/untrusted",null,true,actor,null)));
        assertThatThrownBy(()->service.migrate(input,context)).extracting("errorCode").isEqualTo(TaskErrorCode.PROJECT_MISMATCH);
        verify(fixedSources,never()).prepare(any());
    }

    @Test
    void rejectsTaskMismatchAndInvalidInput() throws Exception {
        var mismatch = new AiMigrationInput(project, runId, scanRun, revision, selection, Map.of());
        when(repository.findByTaskId(taskId)).thenReturn(Optional.of(new AiMigrationRunView(runId, project,
                UUID.randomUUID(), scanRun, revision, "PENDING", Map.of(), 0, 0, 0, 0, profileId, runtimeId, null,
                null, null)));
        assertThatThrownBy(() -> service.migrate(mismatch, context))
                .isInstanceOf(TaskExecutionException.class);

        assertThatThrownBy(() -> service.migrate(null, context))
                .isInstanceOf(TaskExecutionException.class)
                .hasMessageContaining("输入非法");
        verify(agentRuntime, never()).run(any(), any(), any(), any());
    }

    @Test
    void rejectsEmptyProjection() throws Exception {
        when(kbScanRepository.listAllFindingViews(scanRun)).thenReturn(List.of(finding("finding:x", "test_asset")));
        assertThatThrownBy(() -> service.migrate(input, context))
                .isInstanceOf(TaskExecutionException.class)
                .extracting("errorCode").isEqualTo(TaskErrorCode.AI_MIGRATION_NO_ENTRIES);
    }

    @Test
    void translatesInvalidOutputToNonRetryableCode() throws Exception {
        when(agentRuntime.run(any(), any(), any(), any(), any())).thenThrow(new IOException("AGENT_OUTPUT_INVALID"));
        assertThatThrownBy(() -> service.migrate(input, context))
                .extracting("errorCode").isEqualTo(TaskErrorCode.AI_MIGRATION_OUTPUT_INVALID);
    }

    @Test
    void translatesMissingModelIdentityToNotConfiguredCode() throws Exception {
        when(agentRuntime.run(any(), any(), any(), any(), any())).thenThrow(ModelExecutionSelection.missing());
        assertThatThrownBy(() -> service.migrate(input, context))
                .extracting("errorCode").isEqualTo(TaskErrorCode.AI_MIGRATION_MODEL_NOT_CONFIGURED);
    }

    @Test
    void translatesOtherExecutionFailuresToGenericCode() throws Exception {
        when(agentRuntime.run(any(), any(), any(), any(), any())).thenThrow(new IOException("AI_MIGRATION_AGENT_TIMEOUT"));
        assertThatThrownBy(() -> service.migrate(input, context))
                .extracting("errorCode").isEqualTo(TaskErrorCode.HANDLER_FAILED);
    }

    @Test
    void translatesDeterministicallyReproducibleFailuresToNonRetryableCode() throws Exception {
        // 工作区被篡改、执行器配置无效、补丁生成失败：重跑同一任务结果相同，
        // 重试只会重复消耗一次完整的代理运行。
        for (String cause : List.of("AI_MIGRATION_BASELINE_MODIFIED", "AI_MIGRATION_INPUT_MODIFIED",
                "AI_MIGRATION_EXECUTOR_MODE_INVALID", "AI_MIGRATION_EXECUTOR_UNAVAILABLE",
                "AI_MIGRATION_SOURCE_PATH_UNSAFE", "AI_MIGRATION_SOURCE_SYMLINK", "AI_MIGRATION_DIFF_FAILED")) {
            // doAnswer 不会在打桩时调用已有 stub（when(...) 形式会先触发上一轮的抛异常 stub）。
            String current = cause;
            org.mockito.Mockito.doAnswer(invocation -> { throw new IOException(current); })
                    .when(agentRuntime).run(any(), any(), any(), any(), any());
            assertThatThrownBy(() -> service.migrate(input, context))
                    .describedAs(current)
                    .isInstanceOf(TaskExecutionException.class)
                    .extracting("errorCode").isEqualTo(TaskErrorCode.AI_MIGRATION_NOT_RETRYABLE);
        }
    }

    @Test
    void keepsTransientFailuresRetryable() throws Exception {
        // 技能克隆失败、代理超时、代理异常退出可能是瞬时的（网络、模型侧），重试有意义。
        for (String cause : List.of("AI_MIGRATION_SKILL_CLONE_FAILED: GIT_FAILED(128)",
                "AI_MIGRATION_AGENT_TIMEOUT", "AI_MIGRATION_AGENT_FAILED")) {
            String current = cause;
            org.mockito.Mockito.doAnswer(invocation -> { throw new IOException(current); })
                    .when(agentRuntime).run(any(), any(), any(), any(), any());
            assertThatThrownBy(() -> service.migrate(input, context))
                    .describedAs(current)
                    .extracting("errorCode").isEqualTo(TaskErrorCode.HANDLER_FAILED);
        }
    }

    @Test
    void explainsNonRetryableFailureReasonToUser() throws Exception {
        when(agentRuntime.run(any(), any(), any(), any(), any())).thenThrow(new IOException("AI_MIGRATION_BASELINE_MODIFIED"));
        assertThatThrownBy(() -> service.migrate(input, context))
                .isInstanceOf(TaskExecutionException.class)
                .hasMessageContaining("迁移基准在工作区中被改动");
    }

    @Test
    void doesNotMarkSuccessWhenArtifactWriteFails() throws Exception {
        when(agentRuntime.run(any(), any(), eq(selection), eq(context), any()))
                .thenReturn(new AiMigrationAgentRuntime.Executed(executedResult(), "+ diff".getBytes()));
        when(storedArtifactService.storeFile(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IOException("disk full"));
        assertThatThrownBy(() -> service.migrate(input, context))
                .isInstanceOf(TaskExecutionException.class);
        verify(repository, never()).finish(any(), any(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), any());
    }

    private cn.rvport.backend.ai.migration.AiMigrationResultValidator.Result executedResult() {
        try {
            return AiMigrationResultValidator.validate(List.of("finding:a", "finding:b", "finding:c"), mapper.readTree("""
                    {"entries":[
                      {"id":"finding:a","status":"DONE","changeSummary":"替换","files":["src/a.c"]},
                      {"id":"finding:b","status":"NO_WORK_NEEDED","reason":"已有分支"},
                      {"id":"finding:c","status":"PENDING"}
                    ]}
                    """));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private StoredArtifactView artifact() {
        return new StoredArtifactView(UUID.randomUUID(), project, taskId, StoredArtifactOwnerType.AI_MIGRATION,
                runId, "MIGRATION_DIFF", "bucket", "object", "text/x-diff", 1, "sha", Map.of(), null);
    }

    private AiMigrationRunView runView() {
        return new AiMigrationRunView(runId, project, taskId, scanRun, revision, "PENDING", Map.of(), 0, 0, 0, 0,
                profileId, runtimeId, null, null, null);
    }

    private SourceRevisionView revision() {
        return new SourceRevisionView(revision, project, null, "v1", null, null, null, null, null,
                "/tmp/working-copy", null, true, actor, null);
    }

    private FindingView finding(String scannerId, String factKind) {
        return new FindingView(UUID.randomUUID(), project, scanRun, revision, "rule", "category", "high", "标题",
                "原因", "src/a.c", 1, 1, "sym", Map.of("scannerFindingId", scannerId, "factKind", factKind,
                        "actionable", true), "建议", "fp", "DETECTED", null);
    }

    @Test
    void translatesModelConnectionMissingIOExceptionToBusinessErrorCode() {
        var translated = service.translate(new java.io.IOException("AI_MIGRATION_MODEL_NOT_CONFIGURED"));
        assertThat(translated.errorCode()).isEqualTo(TaskErrorCode.AI_MIGRATION_MODEL_NOT_CONFIGURED);
        assertThat(translated.getMessage()).contains("模型配置").contains("Model Configuration");
    }
}
