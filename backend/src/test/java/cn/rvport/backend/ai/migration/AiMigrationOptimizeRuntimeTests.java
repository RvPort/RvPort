package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerService;
import cn.rvport.backend.agentruntime.AgentModelRuntimeConfig;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.modelprofile.ModelProfileService;
import cn.rvport.backend.modelprofile.ModelProfileStage;
import cn.rvport.backend.task.TaskErrorCode;
import cn.rvport.backend.task.TaskExecutionException;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.task.TaskView;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 优化运行时的资格链与终态收口：markRunning 前的快速失败必须把 run 落 FAILED
 * （否则 PENDING 永挂，被 hasActiveByMigrationRun 判活跃 → 该迁移无法再次发起）。
 */
@ExtendWith(MockitoExtension.class)
class AiMigrationOptimizeRuntimeTests {

    @Mock AiMigrationOptimizeRepository optimizeRepository;
    @Mock AiMigrationRepository migrationRepository;
    @Mock AiMigrationVerifyRepository verifyRepository;
    @Mock ModelProfileService models;
    @Mock ExecutorContainerService containers;
    @Mock TaskExecutionContext context;

    @TempDir
    Path workspaceRoot;

    final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    final UUID projectId = UUID.randomUUID();
    final UUID migrationRunId = UUID.randomUUID();
    final UUID optimizeRunId = UUID.randomUUID();
    final UUID verifyRunId = UUID.randomUUID();
    final UUID taskId = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();

    AiMigrationOptimizeRuntime runtime;
    AiMigrationOptimizeRunView pendingRun;
    AiMigrationRunView succeededRun;

    @BeforeEach
    void setUp() {
        var props = AiMigrationExecutorProperties.forMode("container", workspaceRoot.toString(), null);
        runtime = new AiMigrationOptimizeRuntime(optimizeRepository, migrationRepository, verifyRepository,
                new AiMigrationWorkspaceGateway(props), models, props, containers,
                org.mockito.Mockito.mock(cn.rvport.backend.artifact.StoredArtifactService.class), mapper);
        pendingRun = new AiMigrationOptimizeRunView(optimizeRunId, projectId, taskId, migrationRunId,
                verifyRunId, "PENDING", Map.of(), OffsetDateTime.now(), null, null);
        succeededRun = new AiMigrationRunView(migrationRunId, projectId, UUID.randomUUID(), null,
                UUID.randomUUID(), "SUCCEEDED", Map.of(), 0, 0, 0, 0, null, null,
                OffsetDateTime.now(), null, null);
        var task = new TaskView(taskId, projectId, "AI_MIGRATION_OPTIMIZE", TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 3600, null, null, 0);
        when(context.task()).thenReturn(task);
        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get())
                .when(context).publish(any(Supplier.class));
        seedWorkspace();
    }

    private void seedWorkspace() {
        try {
            Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
            Files.createDirectories(repo.resolve("input"));
            Files.createDirectories(repo.resolve("output"));
            Files.writeString(repo.resolve("input/scan_result.json"), "{}");
            Files.writeString(repo.resolve("output/migration_result.json"),
                    "{\"entries\":[{\"id\":\"seed-1\",\"status\":\"DONE\",\"changeSummary\":\"seed\"}]}");
        } catch (IOException seedingFailure) {
            throw new IllegalStateException(seedingFailure);
        }
    }

    private AiMigrationOptimizeInput input() {
        return new AiMigrationOptimizeInput(projectId, optimizeRunId, migrationRunId, verifyRunId, "abc123");
    }

    /** markRunning 前模型解析失败：run 必须落 FAILED 终态（单飞行守卫不再永久阻塞）。 */
    @Test
    void resolveModelFailureBeforeMarkRunningFailsRun() {
        when(optimizeRepository.findByTaskId(taskId)).thenReturn(java.util.Optional.of(pendingRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(succeededRun));
        when(verifyRepository.findRun(verifyRunId)).thenReturn(java.util.Optional.of(
                new AiMigrationVerifyRunView(verifyRunId, projectId, taskId, migrationRunId, "SUCCEEDED",
                        Map.of(), OffsetDateTime.now(), null, null)));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor)))
                .thenThrow(new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                        "MODEL_ASSIGNMENT_MISSING", "AI 迁移阶段未绑定模型 profile"));

        assertThatThrownBy(() -> runtime.optimize(input(), context))
                .isInstanceOf(TaskExecutionException.class)
                .satisfies(ex -> assertThat(((TaskExecutionException) ex).errorCode())
                        .isEqualTo(TaskErrorCode.AI_MIGRATION_MODEL_NOT_CONFIGURED));

        // 终态收口：PENDING → FAILED（否则 hasActiveByMigrationRun 永久判活跃）
        verify(optimizeRepository).finish(eq(optimizeRunId), eq("FAILED"), any());
        verify(optimizeRepository, org.mockito.Mockito.never()).markRunning(any());
    }

    /** 正常路径接线：资格通过后 markRunning 先于容器执行。 */
    @Test
    void happyPathMarksRunningBeforeContainerExecution() throws Exception {
        when(optimizeRepository.findByTaskId(taskId)).thenReturn(java.util.Optional.of(pendingRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(succeededRun));
        when(verifyRepository.findRun(verifyRunId)).thenReturn(java.util.Optional.of(
                new AiMigrationVerifyRunView(verifyRunId, projectId, taskId, migrationRunId, "SUCCEEDED",
                        Map.of(), OffsetDateTime.now(), null, null)));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor))).thenReturn(config());
        // 容器 mock 抛错即结束主流程（已过 markRunning）；本测试只钉次序。
        // attemptId 取任意值匹配（context.attemptId() 未 stub，返回 null）。
        org.mockito.Mockito.doThrow(new RuntimeException("stop-here")).when(containers)
                .executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                        org.mockito.ArgumentMatchers.nullable(UUID.class), any(Path.class), any(),
                        any(Path.class), any());

        assertThatThrownBy(() -> runtime.optimize(input(), context))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("stop-here");

        verify(optimizeRepository).markRunning(optimizeRunId);
    }

    private AgentModelRuntimeConfig config() {
        var managed = new cn.rvport.backend.jooq.tables.records.AgentRuntimesRecord();
        managed.setId(UUID.randomUUID());
        managed.setAgentType("OPENCODE");
        var profile = new cn.rvport.backend.jooq.tables.records.ModelProfilesRecord();
        profile.setId(UUID.randomUUID());
        profile.setOwnerUserId(actor);
        return new AgentModelRuntimeConfig(managed, profile, new cn.rvport.backend.codexprovider.CodexProviderResolvedConfig(
                true, "opencode", cn.rvport.backend.codexprovider.CodexProviderType.OPENAI_COMPATIBLE,
                "http://mock.invalid/v1", "fixture-model", cn.rvport.backend.codexprovider.CodexProviderWireApi.CHAT,
                "fake-key", 10, 1800));
    }
}
