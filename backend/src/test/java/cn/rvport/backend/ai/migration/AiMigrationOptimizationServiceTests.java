package cn.rvport.backend.ai.migration;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.task.TaskResponse;
import cn.rvport.backend.task.TaskService;
import cn.rvport.backend.task.TaskCreateCommand;
import cn.rvport.backend.project.ProjectAccessService;
import cn.rvport.backend.kb.KbScanRepository;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.modelprofile.ModelProfileService;
import cn.rvport.backend.audit.AuditLogService;
import cn.rvport.backend.artifact.StoredArtifactRepository;
import cn.rvport.backend.task.RvPortTaskTypes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 性能优化第三步（发起端）：资格链与单飞行守卫（镜像 AiMigrationVerificationServiceTests 形态）。 */
@ExtendWith(MockitoExtension.class)
class AiMigrationOptimizationServiceTests {

    @Mock AiMigrationRepository migrationRepository;
    @Mock AiMigrationVerifyRepository verifyRepository;
    @Mock AiMigrationOptimizeRepository optimizeRepository;
    @Mock ProjectAccessService projectAccessService;
    @Mock TaskService taskService;
    @Mock ModelProfileService models;
    @Mock AuditLogService auditLogService;
    @Mock AiMigrationWorkspaceGateway workspaceGateway;

    AiMigrationService service;
    UUID projectId = UUID.randomUUID();
    UUID migrationRunId = UUID.randomUUID();
    UUID verifyRunId = UUID.randomUUID();
    UUID actorId = UUID.randomUUID();
    AiMigrationRunView succeededRun;
    AiMigrationOptimizeRunView succeededOptimize;

    @BeforeEach
    void setUp() {
        Mockito.reset(migrationRepository, verifyRepository, optimizeRepository,
                projectAccessService, taskService, auditLogService, workspaceGateway);
        service = new AiMigrationService(migrationRepository, mock(KbScanRepository.class),
                mock(SourceRepository.class), projectAccessService, taskService, models, auditLogService,
                mock(StoredArtifactRepository.class), null, null, verifyRepository,
                optimizeRepository, workspaceGateway);
        succeededRun = new AiMigrationRunView(migrationRunId, projectId, UUID.randomUUID(), null,
                UUID.randomUUID(), "SUCCEEDED", java.util.Map.of(), 0, 0, 0, 0, null, null,
                OffsetDateTime.now(), null, null);
        succeededOptimize = new AiMigrationOptimizeRunView(UUID.randomUUID(), projectId,
                UUID.randomUUID(), migrationRunId, verifyRunId, "SUCCEEDED", java.util.Map.of(),
                OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now());
    }

    @Test
    void createOptimizationRejectsUnsucceededMigration() {
        var pendingRun = new AiMigrationRunView(migrationRunId, projectId, UUID.randomUUID(), null,
                UUID.randomUUID(), "RUNNING", java.util.Map.of(), 0, 0, 0, 0, null, null,
                OffsetDateTime.now(), null, null);
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(pendingRun));
        assertThatThrownBy(() -> service.createOptimization(projectId, migrationRunId, actorId, true, null))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code())
                        .isEqualTo("AI_MIGRATION_OPTIMIZE_RUN_NOT_SUCCEEDED"));
        verify(optimizeRepository, Mockito.never()).createRun(any(), any(), any(), any(), any());
    }

    @Test
    void createOptimizationRejectsCrossProjectMigration() {
        UUID otherProject = UUID.randomUUID();
        var otherRun = new AiMigrationRunView(migrationRunId, otherProject, UUID.randomUUID(), null,
                UUID.randomUUID(), "SUCCEEDED", java.util.Map.of(), 0, 0, 0, 0, null, null,
                OffsetDateTime.now(), null, null);
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(otherRun));
        assertThatThrownBy(() -> service.createOptimization(projectId, migrationRunId, actorId, true, null))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("AI_MIGRATION_RUN_NOT_FOUND"));
    }

    @Test
    void createOptimizationRequiresSucceededVerification() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(succeededRun));
        // 无任何成功验证 → VERIFY_NOT_SUCCEEDED（优化前置：正确性未收口）
        when(optimizeRepository.latestSucceededVerifyRunIdByMigrationRun(migrationRunId))
                .thenReturn(java.util.Optional.empty());
        assertThatThrownBy(() -> service.createOptimization(projectId, migrationRunId, actorId, true, null))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code())
                        .isEqualTo("AI_MIGRATION_OPTIMIZE_VERIFY_NOT_SUCCEEDED"));
        verify(optimizeRepository, Mockito.never()).createRun(any(), any(), any(), any(), any());
    }

    @Test
    void createOptimizationRejectsSingleFlightConflict() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(succeededRun));
        when(optimizeRepository.latestSucceededVerifyRunIdByMigrationRun(migrationRunId))
                .thenReturn(java.util.Optional.of(verifyRunId));
        when(optimizeRepository.hasActiveByMigrationRun(migrationRunId)).thenReturn(true);
        assertThatThrownBy(() -> service.createOptimization(projectId, migrationRunId, actorId, true, null))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code())
                        .isEqualTo("AI_MIGRATION_OPTIMIZE_ALREADY_RUNNING"));
        verify(optimizeRepository, Mockito.never()).createRun(any(), any(), any(), any(), any());
    }

    @Test
    void createOptimizationRejectsUnboundModelStageBeforeTaskCreation() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(succeededRun));
        when(optimizeRepository.latestSucceededVerifyRunIdByMigrationRun(migrationRunId))
                .thenReturn(java.util.Optional.of(verifyRunId));
        when(optimizeRepository.hasActiveByMigrationRun(migrationRunId)).thenReturn(false);
        // 模型未绑定：发起即快速失败（同 createMigration 的 resolveStageBinding 语义），
        // 不允许落成 PENDING 任务 + PENDING run 后在执行端死锁单飞行守卫。
        when(models.resolveAgentForStage(cn.rvport.backend.modelprofile.ModelProfileStage.AI_MIGRATION, actorId))
                .thenThrow(new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                        "MODEL_ASSIGNMENT_MISSING", "AI 迁移阶段未绑定模型 profile"));
        assertThatThrownBy(() -> service.createOptimization(projectId, migrationRunId, actorId, true, null))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code())
                        .isEqualTo("AI_MIGRATION_MODEL_NOT_CONFIGURED"));
        verify(taskService, Mockito.never()).create(any(TaskCreateCommand.class));
        verify(optimizeRepository, Mockito.never()).createRun(any(), any(), any(), any(), any());
    }

    @Test
    void createOptimizationSuccessCreatesTaskAndRunRow() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(succeededRun));
        when(optimizeRepository.latestSucceededVerifyRunIdByMigrationRun(migrationRunId))
                .thenReturn(java.util.Optional.of(verifyRunId));
        when(optimizeRepository.hasActiveByMigrationRun(migrationRunId)).thenReturn(false);
        UUID taskId = UUID.randomUUID();
        when(workspaceGateway.headHash(migrationRunId)).thenReturn("abc123");
        when(taskService.create(any(TaskCreateCommand.class))).thenReturn(new TaskResponse(taskId,
                projectId, "AI_MIGRATION_OPTIMIZE",
                cn.rvport.backend.task.TaskStatus.PENDING, 0, null, null, null, null, null, null, null, null));
        TaskResponse task = service.createOptimization(projectId, migrationRunId, actorId, true, null);
        assertThat(task.id()).isEqualTo(taskId);
        verify(optimizeRepository).createRun(any(UUID.class), eq(projectId), eq(migrationRunId),
                eq(verifyRunId), eq(taskId));
        verify(auditLogService).record(eq(projectId), eq(actorId), eq("ai.migration.optimize.create"),
                eq("ai_migration_optimize_run"), any(UUID.class), any(), any());
        verify(workspaceGateway).headHash(migrationRunId);
    }
}
