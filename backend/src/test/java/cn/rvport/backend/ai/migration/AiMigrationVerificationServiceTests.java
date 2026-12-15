package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.rvport.backend.audit.AuditLogService;
import cn.rvport.backend.artifact.StoredArtifactRepository;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.modelprofile.ModelProfileService;
import cn.rvport.backend.project.ProjectAccessService;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.task.TaskCreateCommand;
import cn.rvport.backend.task.TaskResponse;
import cn.rvport.backend.task.TaskService;
import cn.rvport.backend.task.TaskStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** createVerification 发起链：SUCCEEDED 校验、workspace 可用性、并发互斥、verifyRunId 先于任务生成。 */
@ExtendWith(MockitoExtension.class)
class AiMigrationVerificationServiceTests {

    @Mock AiMigrationVerifyRepository verifyRepository;
    @Mock AiMigrationRepository migrationRepository;
    @Mock SourceRepository sourceRepository;
    @Mock ProjectAccessService projectAccessService;
    @Mock TaskService taskService;
    @Mock ModelProfileService models;
    @Mock AuditLogService auditLogService;
    @Mock StoredArtifactRepository storedArtifactRepository;
    @Mock AiMigrationWorkspaceGateway workspaceGateway;

    @TempDir
    Path tempDir;

    AiMigrationService service;
    UUID projectId = UUID.randomUUID();
    UUID migrationRunId = UUID.randomUUID();
    UUID actorId = UUID.randomUUID();
    AiMigrationRunView succeededRun;

    @BeforeEach
    void setUp() {
        // 既有构造参数表尾部追加 verifyRepository、workspaceGateway；其余为既有依赖的 null 占位
        service = new AiMigrationService(migrationRepository, null, sourceRepository, projectAccessService,
                taskService, models, auditLogService, storedArtifactRepository, null, null,
                verifyRepository, null, workspaceGateway);
        succeededRun = new AiMigrationRunView(migrationRunId, projectId, UUID.randomUUID(), null,
                UUID.randomUUID(), "SUCCEEDED", Map.of(), 0, 0, 0, 0, null, null,
                OffsetDateTime.now(), null, null);
    }

    private AiMigrationRunView runWithStatus(String status) {
        return new AiMigrationRunView(migrationRunId, projectId, UUID.randomUUID(), null,
                UUID.randomUUID(), status, Map.of(), 0, 0, 0, 0, null, null,
                OffsetDateTime.now(), null, null);
    }

    @Test
    void createVerificationRejectsNonSucceededMigrationRun() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(runWithStatus("RUNNING")));
        assertThatThrownBy(() -> service.createVerification(projectId, migrationRunId, actorId, false, null))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("AI_MIGRATION_VERIFY_RUN_NOT_SUCCEEDED"));
    }

    @Test
    void createVerificationRejectsMissingWorkspaceForNonGitRun() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(workspaceGateway.gitRepoAvailable(migrationRunId)).thenReturn(false);
        assertThatThrownBy(() -> service.createVerification(projectId, migrationRunId, actorId, false, null))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("AI_MIGRATION_VERIFY_WORKSPACE_UNAVAILABLE"));
    }

    @Test
    void createVerificationRejectsConcurrentActiveVerification() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(workspaceGateway.gitRepoAvailable(migrationRunId)).thenReturn(true);
        // 谱系资格链（修订 1）先于并发互斥执行：本用例聚焦并发码，须先通过资格链
        when(workspaceGateway.migrationArtifactCommitExists(migrationRunId)).thenReturn(true);
        when(workspaceGateway.readMigrationEntryStatuses(migrationRunId)).thenReturn(null);
        when(verifyRepository.hasActiveByMigrationRun(migrationRunId)).thenReturn(true);
        assertThatThrownBy(() -> service.createVerification(projectId, migrationRunId, actorId, false, null))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("AI_MIGRATION_VERIFY_ALREADY_RUNNING"));
    }

    @Test
    void createVerificationGeneratesRunIdBeforeTaskCreation() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(workspaceGateway.gitRepoAvailable(migrationRunId)).thenReturn(true);
        when(workspaceGateway.migrationArtifactCommitExists(migrationRunId)).thenReturn(true);
        // 旧 run 无 migration_result.json（null）→ 资格链放行
        when(workspaceGateway.readMigrationEntryStatuses(migrationRunId)).thenReturn(null);
        when(verifyRepository.hasActiveByMigrationRun(migrationRunId)).thenReturn(false);
        AtomicReference<Map<String, ?>> capturedInput = new AtomicReference<>();
        when(taskService.create(any(TaskCreateCommand.class))).thenAnswer(inv -> {
            capturedInput.set(((TaskCreateCommand) inv.getArgument(0)).inputSnapshot());
            return new TaskResponse(UUID.randomUUID(), projectId, "AI_MIGRATION_VERIFY", TaskStatus.PENDING,
                    0, null, null, null, null, null, null, null, Map.of());
        });
        service.createVerification(projectId, migrationRunId, actorId, false, null);
        assertThat(capturedInput.get()).containsKeys("verifyRunId", "migrationRunId", "projectId", "sourceRevisionId");
        // verifyRunId 同源不变量：任务输入里的 verifyRunId 与写库收到的 verifyRunId 是同一个 ID。
        var runIdCaptor = ArgumentCaptor.forClass(UUID.class);
        org.mockito.Mockito.verify(verifyRepository).createRun(runIdCaptor.capture(), any(UUID.class),
                any(UUID.class), any(UUID.class));
        assertThat(runIdCaptor.getValue())
                .isEqualTo(UUID.fromString((String) capturedInput.get().get("verifyRunId")));
    }

    @Test
    void listVerificationsRejectsMigrationRunFromAnotherProject() {
        UUID otherProjectId = UUID.randomUUID();
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(
                new AiMigrationRunView(migrationRunId, otherProjectId, UUID.randomUUID(), null,
                        UUID.randomUUID(), "SUCCEEDED", Map.of(), 0, 0, 0, 0, null, null,
                        OffsetDateTime.now(), null, null)));
        assertThatThrownBy(() -> service.listVerifications(projectId, migrationRunId, actorId, false))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("AI_MIGRATION_RUN_NOT_FOUND"));
    }

    @Test
    void listVerificationsRejectsMissingMigrationRun() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.listVerifications(projectId, migrationRunId, actorId, false))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("AI_MIGRATION_RUN_NOT_FOUND"));
    }

    @Test
    void listVerificationsReturnsRunsForOwnedMigrationRun() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        var verifyRun = new AiMigrationVerifyRunView(UUID.randomUUID(), projectId, UUID.randomUUID(),
                migrationRunId, "SUCCEEDED", Map.of(), OffsetDateTime.now(), null, null);
        when(verifyRepository.listByMigrationRun(migrationRunId)).thenReturn(List.of(verifyRun));
        assertThat(service.listVerifications(projectId, migrationRunId, actorId, false))
                .extracting(AiMigrationVerifyResponse::id)
                .containsExactly(verifyRun.id());
    }

    // ---------- 谱系化资格链（修订 1 切片 1）：ai-finish 提交 + DONE 条目 + verifiedHead ----------

    /** 谱系资格链通过剧本的公共前置：SUCCEEDED run + git 工作区可用。 */
    private void stubWorkspaceAvailable() {
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(workspaceGateway.gitRepoAvailable(migrationRunId)).thenReturn(true);
    }

    @Test
    void createVerificationRejectsMigrationWithoutAnyDoneEntries() {
        stubWorkspaceAvailable();
        when(workspaceGateway.migrationArtifactCommitExists(migrationRunId)).thenReturn(true);
        when(workspaceGateway.readMigrationEntryStatuses(migrationRunId))
                .thenReturn(List.of("NO_WORK_NEEDED", "NO_WORK_NEEDED"));
        assertThatThrownBy(() -> service.createVerification(projectId, migrationRunId, actorId, false, null))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("AI_MIGRATION_VERIFY_NOTHING_TO_VERIFY"));
        verify(taskService, never()).create(any(TaskCreateCommand.class));
    }

    @Test
    void createVerificationRejectsMigrationWithoutArtifactCommit() {
        // ai-finish 提交都不存在 = 迁移从未产出改动链，语义与空 DONE 合并同码拦截
        stubWorkspaceAvailable();
        when(workspaceGateway.migrationArtifactCommitExists(migrationRunId)).thenReturn(false);
        assertThatThrownBy(() -> service.createVerification(projectId, migrationRunId, actorId, false, null))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("AI_MIGRATION_VERIFY_NOTHING_TO_VERIFY"));
        verify(taskService, never()).create(any(TaskCreateCommand.class));
    }

    @Test
    void createVerificationProceedsWhenDoneEntriesExist() {
        stubWorkspaceAvailable();
        when(workspaceGateway.migrationArtifactCommitExists(migrationRunId)).thenReturn(true);
        when(workspaceGateway.readMigrationEntryStatuses(migrationRunId))
                .thenReturn(List.of("DONE", "NO_WORK_NEEDED"));
        when(workspaceGateway.headHash(migrationRunId)).thenReturn("b".repeat(40));
        when(verifyRepository.hasActiveByMigrationRun(migrationRunId)).thenReturn(false);
        AtomicReference<Map<String, ?>> capturedInput = new AtomicReference<>();
        when(taskService.create(any(TaskCreateCommand.class))).thenAnswer(inv -> {
            capturedInput.set(((TaskCreateCommand) inv.getArgument(0)).inputSnapshot());
            return new TaskResponse(UUID.randomUUID(), projectId, "AI_MIGRATION_VERIFY", TaskStatus.PENDING,
                    0, null, null, null, null, null, null, null, Map.of());
        });
        assertThatCode(() -> service.createVerification(projectId, migrationRunId, actorId, false, null))
                .doesNotThrowAnyException();
        // verifiedHead 指纹：run 仓库 HEAD（40 位 hex）进入任务输入，供 Runtime summary 与修复通道定位
        assertThat((String) capturedInput.get().get("verifiedHead")).isEqualTo("b".repeat(40));
    }

    @Test
    void createVerificationSkipsEntryCheckWhenMigrationResultMissing() {
        // migration_result.json 缺失（旧 run / 非 git 布局）→ 放行，不误伤存量运行
        stubWorkspaceAvailable();
        when(workspaceGateway.migrationArtifactCommitExists(migrationRunId)).thenReturn(true);
        when(workspaceGateway.readMigrationEntryStatuses(migrationRunId)).thenReturn(null);
        when(workspaceGateway.headHash(migrationRunId)).thenReturn("c".repeat(40));
        when(verifyRepository.hasActiveByMigrationRun(migrationRunId)).thenReturn(false);
        when(taskService.create(any(TaskCreateCommand.class))).thenAnswer(inv ->
                new TaskResponse(UUID.randomUUID(), projectId, "AI_MIGRATION_VERIFY", TaskStatus.PENDING,
                        0, null, null, null, null, null, null, null, Map.of()));
        assertThatCode(() -> service.createVerification(projectId, migrationRunId, actorId, false, null))
                .doesNotThrowAnyException();
        verify(taskService).create(any(TaskCreateCommand.class));
    }

    @Test
    void createVerificationStillSucceedsWithoutBaselineFreeze() {
        // 模拟"人工编辑后"：ai-finish 在历史 + statuses 含 DONE → 放行。
        // 注：移出 SourceTaskGate.TYPES 后不再有 sourceBaseline 注入与 requireUnchanged —— 该行为由
        // SourceTaskGateTests 一例钉住：TYPES.contains(AI_MIGRATION_VERIFY)==false
        stubWorkspaceAvailable();
        when(workspaceGateway.migrationArtifactCommitExists(migrationRunId)).thenReturn(true);
        when(workspaceGateway.readMigrationEntryStatuses(migrationRunId)).thenReturn(List.of("DONE"));
        when(workspaceGateway.headHash(migrationRunId)).thenReturn("d".repeat(40));
        when(verifyRepository.hasActiveByMigrationRun(migrationRunId)).thenReturn(false);
        AtomicReference<TaskCreateCommand> captured = new AtomicReference<>();
        when(taskService.create(any(TaskCreateCommand.class))).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return new TaskResponse(UUID.randomUUID(), projectId, "AI_MIGRATION_VERIFY", TaskStatus.PENDING,
                    0, null, null, null, null, null, null, null, Map.of());
        });
        assertThatCode(() -> service.createVerification(projectId, migrationRunId, actorId, false, null))
                .doesNotThrowAnyException();
        verify(taskService).create(any(TaskCreateCommand.class));
        // sourceRevisionId 键保留（历史兼容），但 gate 不再消费它做 baseline 锁定
        assertThat(captured.get().inputSnapshot()).containsKey("sourceRevisionId");
    }

    @Test
    void createVerificationToleratesUnreadableHeadWhenCapturingVerifiedHead() {
        // HEAD 读取失败（git 异常）不阻塞发起：verifiedHead 允许为 null
        stubWorkspaceAvailable();
        when(workspaceGateway.migrationArtifactCommitExists(migrationRunId)).thenReturn(true);
        when(workspaceGateway.readMigrationEntryStatuses(migrationRunId)).thenReturn(List.of("DONE"));
        when(workspaceGateway.headHash(migrationRunId)).thenReturn(null);
        when(verifyRepository.hasActiveByMigrationRun(migrationRunId)).thenReturn(false);
        AtomicReference<Map<String, ?>> capturedInput = new AtomicReference<>();
        when(taskService.create(any(TaskCreateCommand.class))).thenAnswer(inv -> {
            capturedInput.set(((TaskCreateCommand) inv.getArgument(0)).inputSnapshot());
            return new TaskResponse(UUID.randomUUID(), projectId, "AI_MIGRATION_VERIFY", TaskStatus.PENDING,
                    0, null, null, null, null, null, null, null, Map.of());
        });
        assertThatCode(() -> service.createVerification(projectId, migrationRunId, actorId, false, null))
                .doesNotThrowAnyException();
        assertThat(capturedInput.get()).containsKey("verifiedHead");
        assertThat(capturedInput.get().get("verifiedHead")).isNull();
    }

    @Test
    void gatewayReadsMigrationEntryStatusesFromRunRepository() throws Exception {
        // 纯实现用例（不 mock gateway）：真目录 + migration_result.json → entries[].status
        var gateway = newGateway();
        Path runDir = tempDir.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(runDir.resolve("output"));
        Files.writeString(runDir.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"a\",\"status\":\"DONE\"},{\"id\":\"b\",\"status\":\"NO_WORK_NEEDED\"}]}");
        assertThat(gateway.readMigrationEntryStatuses(migrationRunId))
                .containsExactly("DONE", "NO_WORK_NEEDED");
        // 文件缺失 → null（旧 run 兼容，放行分支）
        assertThat(gateway.readMigrationEntryStatuses(UUID.randomUUID())).isNull();
        // 坏 JSON → null
        Files.writeString(runDir.resolve("output/migration_result.json"), "{not-json");
        assertThat(gateway.readMigrationEntryStatuses(migrationRunId)).isNull();
    }

    @Test
    void gatewayReportsArtifactCommitOnlyWhenAiFinishExists() throws Exception {
        // 纯实现用例：MigrationRepoService 自身链路造 ai-finish 提交（真 git CLI，容器内可用）
        var gateway = newGateway();
        var repoService = new MigrationRepoService(new MigrationRepoService.ProcessGitCli());
        Path runDir = tempDir.resolve("runs").resolve(migrationRunId.toString());
        repoService.initialize(runDir);
        // 空 git 仓库（无提交）与有 HEAD 但无 ai-finish 仓库都判 false
        assertThat(gateway.migrationArtifactCommitExists(migrationRunId)).isFalse();
        assertThat(gateway.headHash(migrationRunId)).isNull();
        repoService.commitFirstInit(runDir);
        assertThat(gateway.migrationArtifactCommitExists(migrationRunId)).isFalse();
        assertThat(gateway.headHash(migrationRunId)).isNotBlank();
        // ai-finish（type=ai stage:end reason:agent-finish）是实体提交：须有真实文件改动才成提交
        Files.writeString(runDir.resolve("source.c"), "int main(){return 0;}\n");
        repoService.commitAgentFinish(runDir);
        assertThat(gateway.migrationArtifactCommitExists(migrationRunId)).isTrue();
    }

    /** 真实现的 gateway（workspaceRoot=临时目录；git CLI 走容器内 git）。 */
    private AiMigrationWorkspaceGateway newGateway() {
        var props = cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties.forMode(
                "container", tempDir.toString(), null);
        return new AiMigrationWorkspaceGateway(props, new MigrationRepoService(
                new MigrationRepoService.ProcessGitCli()),
                new com.fasterxml.jackson.databind.ObjectMapper());
    }
}
