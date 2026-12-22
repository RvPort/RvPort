package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.rvport.backend.agentruntime.AgentModelRuntimeConfig;
import cn.rvport.backend.audit.AuditLogService;
import cn.rvport.backend.codexprovider.CodexProviderResolvedConfig;
import cn.rvport.backend.codexprovider.CodexProviderType;
import cn.rvport.backend.codexprovider.CodexProviderWireApi;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.jooq.tables.records.AgentRuntimesRecord;
import cn.rvport.backend.jooq.tables.records.ModelProfilesRecord;
import cn.rvport.backend.kb.FindingView;
import cn.rvport.backend.kb.KbScanRepository;
import cn.rvport.backend.kb.KbScanView;
import cn.rvport.backend.modelprofile.ModelProfileService;
import cn.rvport.backend.modelprofile.ModelProfileStage;
import cn.rvport.backend.project.ProjectAccessService;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.source.SourceRevisionView;
import cn.rvport.backend.task.TaskCreateCommand;
import cn.rvport.backend.task.TaskResponse;
import cn.rvport.backend.task.TaskService;
import cn.rvport.backend.task.TaskStatus;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AiMigrationServiceTests {

    final UUID project = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();
    final UUID runId = UUID.randomUUID();
    final UUID taskId = UUID.randomUUID();
    final UUID scanRun = UUID.randomUUID();
    final UUID revision = UUID.randomUUID();
    final UUID profileId = UUID.randomUUID();
    final UUID runtimeId = UUID.randomUUID();

    final AiMigrationRepository repository = mock(AiMigrationRepository.class);
    final KbScanRepository kbScanRepository = mock(KbScanRepository.class);
    final SourceRepository sourceRepository = mock(SourceRepository.class);
    final ProjectAccessService projectAccessService = mock(ProjectAccessService.class);
    final TaskService taskService = mock(TaskService.class);
    final ModelProfileService models = mock(ModelProfileService.class);
    final AuditLogService auditLogService = mock(AuditLogService.class);
    final cn.rvport.backend.artifact.StoredArtifactRepository storedArtifactRepository =
            mock(cn.rvport.backend.artifact.StoredArtifactRepository.class);
    final cn.rvport.backend.artifact.StoredArtifactService storedArtifactService =
            mock(cn.rvport.backend.artifact.StoredArtifactService.class);
    final AiMigrationReportSource reportSource = mock(AiMigrationReportSource.class);
    final AiMigrationService service = new AiMigrationService(repository, kbScanRepository, sourceRepository,
            projectAccessService, taskService, models, auditLogService, storedArtifactRepository, storedArtifactService,
            reportSource, null, null, null);

    @BeforeEach
    void setup() {
        when(reportSource.readiness(project)).thenReturn(Optional.of(
                new AiMigrationReportSource.ReadinessCounts(UUID.randomUUID(), "ctx-report", 3, 3, 0, 1, 0)));
        when(sourceRepository.findActive(project)).thenReturn(Optional.of(revision(
                "/tmp/working-copy")));
        when(kbScanRepository.findLatestSucceededRunBySourceRevision(project, revision))
                .thenReturn(Optional.of(scanView(cn.rvport.backend.task.TaskStatus.SUCCEEDED)));
        when(kbScanRepository.listAllFindingViews(scanRun)).thenReturn(List.of(
                finding("finding:a", "intrinsic_call"),
                finding("finding:b", "macro_invocation")));
        var managed = new AgentRuntimesRecord();
        managed.setId(runtimeId);
        managed.setAgentType("OPENCODE");
        var profile = new ModelProfilesRecord();
        profile.setId(profileId);
        profile.setOwnerUserId(actor);
        var config = new AgentModelRuntimeConfig(managed, profile, new CodexProviderResolvedConfig(true, "opencode",
                CodexProviderType.OPENAI_COMPATIBLE, "http://mock.invalid", "fixture", CodexProviderWireApi.CHAT,
                "fake", 10, 1800));
        when(models.resolveAgentForStage(ModelProfileStage.AI_MIGRATION, actor)).thenReturn(config);
        when(taskService.create(any())).thenReturn(new TaskResponse(UUID.randomUUID(), project, "AI_MIGRATION",
                TaskStatus.PENDING, 0, null, null, null, null, null, null, null, Map.of()));
    }

    @Test
    void createsRunWithFixedExecutionIdentityAndPersistsTaskInput() {
        var task = service.create(project, new AiMigrationRequest(null), actor, false, null);

        assertThat(task.type()).isEqualTo("AI_MIGRATION");
        var command = ArgumentCaptor.forClass(TaskCreateCommand.class);
        verify(taskService).create(command.capture());
        assertThat(command.getValue().inputSnapshot()).containsKeys("projectId", "scanRunId", "sourceRevisionId",
                "selection", "migrationRunId");
        var selection = (Map<?, ?>) command.getValue().inputSnapshot().get("selection");
        assertThat(selection.get("modelProfileId")).isEqualTo(profileId.toString());
        assertThat(selection.get("agentRuntimeId")).isEqualTo(runtimeId.toString());
        // 运行记录以任务输入中的同一个 ID 创建
        verify(repository).createRun(any(UUID.class), eq(project), eq(scanRun), eq(revision), eq(task.id()),
                eq(profileId), eq(runtimeId), any(), any());
        verify(auditLogService).record(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void createsRunWithReportOnlySourceWithoutKbScanSuccessRecord() {
        when(kbScanRepository.findLatestSucceededRunBySourceRevision(project, revision)).thenReturn(Optional.empty());
        var task = service.create(project, null, actor, false, null);
        verify(repository).createRun(any(UUID.class), eq(project), org.mockito.ArgumentMatchers.isNull(),
                eq(revision), eq(task.id()), eq(profileId), eq(runtimeId), any(), any());
        var command = ArgumentCaptor.forClass(TaskCreateCommand.class);
        verify(taskService).create(command.capture());
        assertThat(command.getValue().inputSnapshot().get("scanRunId")).isNull();
        assertThat(command.getValue().inputSnapshot().get("sourceRevisionId")).isEqualTo(revision);
        assertThat(command.getValue().inputSnapshot()).containsKey("reportId");
    }

    @Test
    void taskInputRunIdMatchesActuallyCreatedRun() {
        // 回归：运行 ID 此前在任务创建之后才生成，从不写入任务输入，
        // 导致所有 AI_MIGRATION 任务的 tasks.resource_id 恒为 NULL。
        service.create(project, new AiMigrationRequest(null), actor, false, null);

        var command = ArgumentCaptor.forClass(TaskCreateCommand.class);
        verify(taskService).create(command.capture());
        var runId = ArgumentCaptor.forClass(UUID.class);
        // 预生成 ID 的重载：首参为运行 ID
        verify(repository).createRun(runId.capture(), eq(project), eq(scanRun), eq(revision), any(),
                eq(profileId), eq(runtimeId), any(), any());
        assertThat(command.getValue().inputSnapshot().get("migrationRunId")).isEqualTo(runId.getValue().toString());
    }

    @Test
    void rejectsMissingReportAndZeroProjectableEntries() {
        // 输入源切换（loop change）：报告是唯一权威输入源，无报告优先拒绝
        when(reportSource.readiness(project)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.create(project, null, actor, false, null))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_REPORT_REQUIRED");

        // 有报告但可投影条目为零（readiness 与就绪接口同一口径）
        when(reportSource.readiness(project)).thenReturn(Optional.of(
                new AiMigrationReportSource.ReadinessCounts(UUID.randomUUID(), "ctx", 5, 0, 5, 1, 0)));
        assertThatThrownBy(() -> service.create(project, null, actor, false, null))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_NO_ENTRIES");
        verify(taskService, never()).create(any());
    }

    @Test
    void rejectsUnboundModelStage() {
        when(models.resolveAgentForStage(ModelProfileStage.AI_MIGRATION, actor))
                .thenThrow(new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                        "MODEL_STAGE_NOT_BOUND", "未绑定"));
        assertThatThrownBy(() -> service.create(project, null, actor, false, null))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_MODEL_NOT_CONFIGURED");

    }

    @Test
    void normalizesListPaginationAndAuthorizesDetailAccess() {
        when(repository.countRuns(project)).thenReturn(1L);
        when(repository.listRuns(project, 0, 100)).thenReturn(List.of(runView()));
        var page = service.list(project, -5, 500, actor, false);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).status()).isEqualTo("SUCCEEDED");

        var view = runView();
        when(repository.findRun(view.id())).thenReturn(Optional.of(view));
        var detail = service.detail(view.id(), actor, false);
        assertThat(detail.itemCount()).isEqualTo(3);
        assertThat(AiMigrationResponse.from(view, null).artifacts()).isEmpty();
        verify(projectAccessService, org.mockito.Mockito.times(2)).requireProjectAccess(project, actor, false);

        when(repository.findRun(UUID.randomUUID())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.detail(UUID.randomUUID(), actor, false))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void detailAndListCarryArtifactMetadata() {
        when(repository.countRuns(project)).thenReturn(1L);
        when(repository.listRuns(project, 0, 20)).thenReturn(List.of(runView()));
        when(repository.findRun(any())).thenReturn(Optional.of(runView()));
        var diff = new cn.rvport.backend.artifact.StoredArtifactView(UUID.randomUUID(), project, taskId,
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, runId, "MIGRATION_DIFF",
                "bucket", "key", "text/x-diff", 11, "sha", Map.of(), null);
        when(storedArtifactRepository.listByOwner(
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, runId)).thenReturn(List.of(diff));

        var detail = service.detail(runId, actor, false);
        assertThat(detail.artifacts()).hasSize(1);
        assertThat(detail.artifacts().get(0).artifactType()).isEqualTo("MIGRATION_DIFF");

        var page = service.list(project, 0, 20, actor, false);
        assertThat(page.items().get(0).artifacts()).hasSize(1);
    }

    @Test
    void downloadsPatchAndResultByTypeWithFilename() {
        when(repository.findRun(runId)).thenReturn(Optional.of(runView()));
        var diffArtifact = new cn.rvport.backend.artifact.StoredArtifactView(UUID.randomUUID(), project, taskId,
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, runId, "MIGRATION_DIFF",
                "bucket", "diff-key", "text/x-diff", 5, "sha", Map.of(), null);
        var resultArtifact = new cn.rvport.backend.artifact.StoredArtifactView(UUID.randomUUID(), project, taskId,
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, runId, "MIGRATION_RESULT",
                "bucket", "result-key", "application/json", 7, "sha", Map.of(), null);
        when(storedArtifactRepository.findByOwner(
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, runId, "MIGRATION_DIFF"))
                .thenReturn(Optional.of(diffArtifact));
        when(storedArtifactRepository.findByOwner(
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, runId, "MIGRATION_RESULT"))
                .thenReturn(Optional.of(resultArtifact));
        var diffBytes = new org.springframework.core.io.ByteArrayResource("+patch".getBytes());
        var resultBytes = new org.springframework.core.io.ByteArrayResource("{}".getBytes());
        when(storedArtifactService.download(diffArtifact.id()))
                .thenReturn(new cn.rvport.backend.artifact.StoredArtifactResource(diffArtifact, diffBytes));
        when(storedArtifactService.download(resultArtifact.id()))
                .thenReturn(new cn.rvport.backend.artifact.StoredArtifactResource(resultArtifact, resultBytes));

        var diff = service.downloadArtifact(runId, AiMigrationService.ArtifactKind.DIFF, actor, false);
        assertThat(diff.filename()).isEqualTo("migration-diff.patch");
        assertThat(diff.contentType()).isEqualTo("text/x-diff");
        assertThat(diff.resource()).isSameAs(diffBytes);

        var result = service.downloadArtifact(runId, AiMigrationService.ArtifactKind.RESULT, actor, false);
        assertThat(result.filename()).isEqualTo("migration-result.json");
        assertThat(result.resource()).isSameAs(resultBytes);
        verify(projectAccessService, org.mockito.Mockito.times(2)).requireProjectAccess(project, actor, false);
    }

    @Test
    void downloadReturns404WhenRunOrArtifactMissing() {
        when(repository.findRun(UUID.randomUUID())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.downloadArtifact(UUID.randomUUID(), AiMigrationService.ArtifactKind.DIFF,
                actor, false))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_RUN_NOT_FOUND");

        when(repository.findRun(runId)).thenReturn(Optional.of(runView()));
        when(storedArtifactRepository.findByOwner(any(), any(), any())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.downloadArtifact(runId, AiMigrationService.ArtifactKind.RESULT, actor, false))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_ARTIFACT_NOT_FOUND");
    }

    @Test
    void artifactContentReturnsTextAndTruncatesOverLimit() throws Exception {
        when(repository.findRun(runId)).thenReturn(Optional.of(runView()));
        var artifact = new cn.rvport.backend.artifact.StoredArtifactView(UUID.randomUUID(), project, taskId,
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, runId, "MIGRATION_DIFF",
                "bucket", "diff-key", "text/x-diff", 5, "sha", Map.of(), null);
        when(storedArtifactRepository.findByOwner(any(), any(), any())).thenReturn(Optional.of(artifact));

        var small = new org.springframework.core.io.ByteArrayResource("+a\n-b\n".getBytes());
        when(storedArtifactService.download(artifact.id()))
                .thenReturn(new cn.rvport.backend.artifact.StoredArtifactResource(artifact, small));
        var content = service.artifactContent(runId, AiMigrationService.ArtifactKind.DIFF, actor, false);
        assertThat(content.content()).isEqualTo("+a\n-b\n");
        assertThat(content.truncated()).isFalse();
        assertThat(content.filename()).isEqualTo("migration-diff.patch");
        assertThat(content.kind()).isEqualTo("diff");

        var big = "+line\n".repeat(AiMigrationService.MAX_ARTIFACT_CONTENT_CHARS / 6 + 10);
        when(storedArtifactService.download(artifact.id())).thenReturn(
                new cn.rvport.backend.artifact.StoredArtifactResource(artifact,
                        new org.springframework.core.io.ByteArrayResource(big.getBytes())));
        var truncated = service.artifactContent(runId, AiMigrationService.ArtifactKind.DIFF, actor, false);
        assertThat(truncated.truncated()).isTrue();
        assertThat(truncated.content()).hasSize(AiMigrationService.MAX_ARTIFACT_CONTENT_CHARS);
    }

    @Test
    void artifactContentReadFailureMapsTo404() {
        when(repository.findRun(runId)).thenReturn(Optional.of(runView()));
        var artifact = new cn.rvport.backend.artifact.StoredArtifactView(UUID.randomUUID(), project, taskId,
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, runId, "MIGRATION_RESULT",
                "bucket", "result-key", "application/json", 5, "sha", Map.of(), null);
        when(storedArtifactRepository.findByOwner(any(), any(), any())).thenReturn(Optional.of(artifact));
        var broken = org.mockito.Mockito.mock(org.springframework.core.io.Resource.class);
        when(storedArtifactService.download(artifact.id()))
                .thenReturn(new cn.rvport.backend.artifact.StoredArtifactResource(artifact, broken));
        try {
            when(broken.getInputStream()).thenThrow(new java.io.IOException("gone"));
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }

        assertThatThrownBy(() -> service.artifactContent(runId, AiMigrationService.ArtifactKind.RESULT, actor, false))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_ARTIFACT_NOT_FOUND");
    }

    @Test
    void parsesArtifactKindFromPathValue() {
        assertThat(AiMigrationService.ArtifactKind.fromPathValue("diff"))
                .isEqualTo(AiMigrationService.ArtifactKind.DIFF);
        assertThat(AiMigrationService.ArtifactKind.fromPathValue(" patch "))
                .isEqualTo(AiMigrationService.ArtifactKind.DIFF);
        assertThat(AiMigrationService.ArtifactKind.fromPathValue("RESULT"))
                .isEqualTo(AiMigrationService.ArtifactKind.RESULT);
        assertThat(AiMigrationService.ArtifactKind.fromPathValue("nope")).isNull();
        assertThat(AiMigrationService.ArtifactKind.fromPathValue(null)).isNull();
    }

    private AiMigrationRunView runView() {
        return new AiMigrationRunView(runId, project, taskId, scanRun, revision, "SUCCEEDED",
                Map.of(), 3, 2, 1, 0, profileId, runtimeId, null, null, null);
    }
    @Test void versionedDownloadFixesSelectedViewAndKeepsOriginalResultAtFirstVersion() {
        var run=runView();when(repository.findRun(runId)).thenReturn(Optional.of(new AiMigrationRunView(run.id(),project,taskId,scanRun,revision,
                "SUCCEEDED",Map.of("artifactVersion",3L),3,2,1,0,profileId,runtimeId,null,null,null)));
        var resource=new org.springframework.core.io.ByteArrayResource("fixed".getBytes());
        for(var kind:AiMigrationService.ArtifactKind.values()) {
            String type=kind.artifactType()+"_V"+(kind==AiMigrationService.ArtifactKind.RESULT?1:3);
            var artifact=new cn.rvport.backend.artifact.StoredArtifactView(UUID.randomUUID(),project,taskId,
                    cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION,runId,type,"bucket","key",kind.contentType(),5,"sha",Map.of(),null);
            when(storedArtifactRepository.findByOwner(any(),eq(runId),eq(type))).thenReturn(Optional.of(artifact));
            when(storedArtifactService.download(artifact.id())).thenReturn(new cn.rvport.backend.artifact.StoredArtifactResource(artifact,resource));
            assertThat(service.downloadArtifact(runId,kind,actor,false,3L).resource()).isSameAs(resource);
            assertThat(service.downloadArtifact(runId,kind,actor,false).resource()).isSameAs(resource);
        }
        for(long bad:new long[]{-1,0,4})assertThatThrownBy(()->service.downloadArtifact(runId,AiMigrationService.ArtifactKind.DIFF,actor,false,bad))
                .extracting("code").isEqualTo("AI_MIGRATION_ARTIFACT_NOT_FOUND");
        assertThatThrownBy(()->service.downloadArtifact(runId,AiMigrationService.ArtifactKind.DIFF,actor,false,2L))
                .extracting("code").isEqualTo("AI_MIGRATION_ARTIFACT_NOT_FOUND");
        // 旧版第一份产物保留原类型；新视图缺失不能误读该旧文件。
        var legacy=new cn.rvport.backend.artifact.StoredArtifactView(UUID.randomUUID(),project,taskId,
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION,runId,"MIGRATION_DIFF","bucket","old-key","text/x-diff",5,"sha",Map.of(),null);
        when(storedArtifactRepository.findByOwner(any(),eq(runId),eq("MIGRATION_DIFF"))).thenReturn(Optional.of(legacy));
        when(storedArtifactService.download(legacy.id())).thenReturn(new cn.rvport.backend.artifact.StoredArtifactResource(legacy,resource));
        assertThat(service.artifactContent(runId,AiMigrationService.ArtifactKind.DIFF,actor,false,1L).content()).isEqualTo("fixed");
        assertThatThrownBy(()->service.downloadArtifact(runId,AiMigrationService.ArtifactKind.DIFF,actor,false,2L)).extracting("code").isEqualTo("AI_MIGRATION_ARTIFACT_NOT_FOUND");
    }

    private SourceRevisionView revision(String workingCopy) {
        return new SourceRevisionView(revision, project, null, "v1", null, null, null, null, null, workingCopy,
                null, true, actor, null);
    }

    private KbScanView scanView(cn.rvport.backend.task.TaskStatus status) {
        return new KbScanView(scanRun, project, UUID.randomUUID(), revision, null, null, status,
                null, null, null);
    }

    private FindingView finding(String scannerId, String factKind) {
        return new FindingView(UUID.randomUUID(), project, scanRun, revision, "rule", "category", "high", "标题",
                "原因", "src/a.c", 1, 1, "sym", Map.of("scannerFindingId", scannerId, "factKind", factKind,
                        "actionable", true), "建议", "fp", "DETECTED", null);
    }

    @Test
    void resolvesArtifactKindAliasesAndShortCircuitsSerialization() {
        assertThat(AiMigrationService.ArtifactKind.fromPathValue(null)).isNull();
        assertThat(AiMigrationService.ArtifactKind.fromPathValue(" DIFF ")).isEqualTo(AiMigrationService.ArtifactKind.DIFF);
        assertThat(AiMigrationService.ArtifactKind.fromPathValue("patch")).isEqualTo(AiMigrationService.ArtifactKind.DIFF);
        assertThat(AiMigrationService.ArtifactKind.fromPathValue("result")).isEqualTo(AiMigrationService.ArtifactKind.RESULT);
        assertThat(AiMigrationService.ArtifactKind.fromPathValue("source")).isEqualTo(AiMigrationService.ArtifactKind.SOURCE);
        assertThat(AiMigrationService.ArtifactKind.fromPathValue("snapshot")).isEqualTo(AiMigrationService.ArtifactKind.SOURCE);
        assertThat(AiMigrationService.ArtifactKind.fromPathValue("series")).isEqualTo(AiMigrationService.ArtifactKind.PATCH_SERIES);
        assertThat(AiMigrationService.ArtifactKind.fromPathValue("patch-series")).isEqualTo(AiMigrationService.ArtifactKind.PATCH_SERIES);
        assertThat(AiMigrationService.ArtifactKind.fromPathValue("bogus")).isNull();
        assertThat(AiMigrationService.ArtifactContent.of(AiMigrationService.ArtifactKind.DIFF, "d.patch", "x", false).kind()).isEqualTo("diff");
        assertThat(AiMigrationService.ArtifactContent.of(AiMigrationService.ArtifactKind.RESULT, "r.json", "{}", true).kind()).isEqualTo("result");
    }

}
