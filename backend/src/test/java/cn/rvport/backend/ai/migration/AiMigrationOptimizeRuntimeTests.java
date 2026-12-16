package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
import java.nio.charset.StandardCharsets;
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
    @Mock MigrationRepoService repoService;
    @Mock AiMigrationOptimizePublishService publishService;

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
                org.mockito.Mockito.mock(cn.rvport.backend.artifact.StoredArtifactService.class), mapper,
                repoService, publishService);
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

    /** 结果 status=DONE 且存在 optimized_source：自动落盘（rsync 进仓库 + 专用 commit，hash 进 summary）。 */
    @Test
    void doneResultAppliesOptimizedSourceAndCommits() throws Exception {
        seedWorkspace();
        // 真实优化副本：改写 seed 文件 + 新增文件（技能出口形态）
        Path optimized = workspaceRoot.resolve("runs").resolve(migrationRunId.toString())
                .resolve("output").resolve("optimize").resolve("optimized_source");
        Files.createDirectories(optimized.resolve("src"));
        Files.createDirectories(optimized.resolve("include"));
        // workspace input/scan_result.json == optimized_source 的输入基线；改写副本里的同名文件
        Files.writeString(optimized.resolve("src/hot.c"), "int hot(void){return 42;}\n");
        Files.writeString(optimized.resolve("include/hot_tab.h"), "static const int T0[]={0};\n");

        stubContainerSuccessWithResult("""
                {"schemaVersion":"1","status":"DONE","task":"RvPort performance optimization",
                 "hotspots":[{"hotspot":"crc32_stream","tier":"hot"}]}
                """);
        when(optimizeRepository.findByTaskId(taskId)).thenReturn(java.util.Optional.of(pendingRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(succeededRun));
        when(verifyRepository.findRun(verifyRunId)).thenReturn(java.util.Optional.of(
                new AiMigrationVerifyRunView(verifyRunId, projectId, taskId, migrationRunId, "SUCCEEDED",
                        Map.of(), OffsetDateTime.now(), null, null)));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor))).thenReturn(config());
        when(repoService.commitFirstInit(org.mockito.ArgumentMatchers.any(Path.class)))
                .thenReturn("basenbase".repeat(5).substring(0, 40));
        when(repoService.commitOptimizeApply(org.mockito.ArgumentMatchers.any(Path.class),
                org.mockito.ArgumentMatchers.any(Path.class))).thenReturn("c".repeat(40));
        when(publishService.publishOptimizedSource(org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.any(Path.class), anyString(), org.mockito.ArgumentMatchers.any(Path.class)))
                .thenReturn(Map.of("status", "PUBLISHED", "projectCommit", "d".repeat(40),
                        "sourceRevisionId", UUID.randomUUID().toString(), "workspaceState", "BASELINE_PENDING"));

        runtime.optimize(input(), context);

        // run SUCCEEDED 且 summary 携带落盘 commit + 发布状态
        org.mockito.ArgumentCaptor<Map<String, Object>> captor = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(optimizeRepository).finish(eq(optimizeRunId), eq("SUCCEEDED"), captor.capture());
        assertThat(captor.getValue()).containsEntry("appliedCommit", "c".repeat(40));
        verify(repoService).commitOptimizeApply(any(Path.class), eq(optimized));
        // 自动发布已发起（工作区路径 = run 仓库路径）
        verify(publishService).publishOptimizedSource(eq(projectId), eq(taskId),
                org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.any(Path.class),
                eq("c".repeat(40)), eq(optimized));
        assertThat(captor.getValue().get("sourcePublication")).isNotNull();
    }

    /** 发布分叉降级：FAST_FORWARD_BLOCKED 不影响 run SUCCEEDED，summary 记 blocked 状态。 */
    @Test
    void divergedPublishIsDowngradedButRunStillSucceeds() throws Exception {
        seedWorkspace();
        Path optimized = workspaceRoot.resolve("runs").resolve(migrationRunId.toString())
                .resolve("output").resolve("optimize").resolve("optimized_source");
        Files.createDirectories(optimized.resolve("src"));
        Files.writeString(optimized.resolve("src/hot.c"), "int hot(void){return 42;}\n");

        stubContainerSuccessWithResult("""
                {"schemaVersion":"1","status":"DONE","task":"RvPort performance optimization",
                 "hotspots":[{"hotspot":"crc32_stream","tier":"hot"}]}
                """);
        when(optimizeRepository.findByTaskId(taskId)).thenReturn(java.util.Optional.of(pendingRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(succeededRun));
        when(verifyRepository.findRun(verifyRunId)).thenReturn(java.util.Optional.of(
                new AiMigrationVerifyRunView(verifyRunId, projectId, taskId, migrationRunId, "SUCCEEDED",
                        Map.of(), OffsetDateTime.now(), null, null)));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor))).thenReturn(config());
        when(repoService.commitOptimizeApply(org.mockito.ArgumentMatchers.any(Path.class),
                org.mockito.ArgumentMatchers.any(Path.class))).thenReturn("c".repeat(40));
        when(publishService.publishOptimizedSource(org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.any(Path.class), anyString(), org.mockito.ArgumentMatchers.any(Path.class)))
                .thenReturn(Map.of("status", "FAST_FORWARD_BLOCKED",
                        "reason", "项目工作区已前进"));

        runtime.optimize(input(), context);

        org.mockito.ArgumentCaptor<Map<String, Object>> captor = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(optimizeRepository).finish(eq(optimizeRunId), eq("SUCCEEDED"), captor.capture());
        assertThat(captor.getValue()).containsEntry("appliedCommit", "c".repeat(40));
        @SuppressWarnings("unchecked")
        var publication = (Map<String, Object>) captor.getValue().get("sourcePublication");
        assertThat(publication).containsEntry("status", "FAST_FORWARD_BLOCKED");
    }

    /** 宽容出口判定：老 schema 用 result 字段（实测 run cd889be4/1f69ffd8），status 缺失时回退。 */
    @Test
    void legacyResultFieldDoneAlsoApplies() throws Exception {
        seedWorkspace();
        // 老 schema 形态：无 status 字段，优化工程落在 work/（Makefile 顶层）
        Path optimizeDir = workspaceRoot.resolve("runs").resolve(migrationRunId.toString())
                .resolve("output").resolve("optimize");
        Path work = optimizeDir.resolve("work");
        Files.createDirectories(work.resolve("src"));
        Files.writeString(work.resolve("Makefile"), "all:\n\tgcc -o t t.c\n");
        Files.writeString(work.resolve("src/hot.c"), "int hot(void){return 42;}\n");

        stubContainerSuccessWithResult("""
                {"schemaVersion":"1","result":"DONE","task":"RvPort performance optimization",
                 "hotspots":[{"hotspot":"crc32_byte"}]}
                """);
        when(optimizeRepository.findByTaskId(taskId)).thenReturn(java.util.Optional.of(pendingRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(succeededRun));
        when(verifyRepository.findRun(verifyRunId)).thenReturn(java.util.Optional.of(
                new AiMigrationVerifyRunView(verifyRunId, projectId, taskId, migrationRunId, "SUCCEEDED",
                        Map.of(), OffsetDateTime.now(), null, null)));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor))).thenReturn(config());
        when(repoService.commitOptimizeApply(org.mockito.ArgumentMatchers.any(Path.class),
                org.mockito.ArgumentMatchers.any(Path.class))).thenReturn("f".repeat(40));
        when(publishService.publishOptimizedSource(org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.any(Path.class), anyString(), org.mockito.ArgumentMatchers.any(Path.class)))
                .thenReturn(Map.of("status", "PUBLISHED"));

        runtime.optimize(input(), context);

        // result=DONE 也走落盘 + 发布（work/ 回退为工程根）
        verify(repoService).commitOptimizeApply(any(Path.class), eq(work));
        verify(publishService).publishOptimizedSource(eq(projectId), eq(taskId),
                org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.any(Path.class),
                eq("f".repeat(40)), eq(work));
    }

    /** FAIL 出口（TOOL_MISSING）：只归档报告，不落盘、不发布。 */
    @Test
    void failResultSkipsApply() throws Exception {
        stubContainerSuccessWithResult("""
                {"schemaVersion":"1","status":"FAIL","reason":"TOOL_MISSING: llvm-mca",
                 "exitLine":"FAIL: LLVM-MCA-MISSING"}
                """);
        when(optimizeRepository.findByTaskId(taskId)).thenReturn(java.util.Optional.of(pendingRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(java.util.Optional.of(succeededRun));
        when(verifyRepository.findRun(verifyRunId)).thenReturn(java.util.Optional.of(
                new AiMigrationVerifyRunView(verifyRunId, projectId, taskId, migrationRunId, "SUCCEEDED",
                        Map.of(), OffsetDateTime.now(), null, null)));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor))).thenReturn(config());

        runtime.optimize(input(), context);

        verify(optimizeRepository).finish(eq(optimizeRunId), eq("SUCCEEDED"), any());
        verify(repoService, org.mockito.Mockito.never())
                .commitOptimizeApply(any(Path.class), any(Path.class));
    }

    /** 容器成功剧本：写 DONE 样例 optimize_result.json（与真实技能出口同 schema），返回完成。 */
    private void stubContainerSuccessWithResult(String resultJson) throws IOException, InterruptedException {
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                org.mockito.ArgumentMatchers.nullable(UUID.class), any(Path.class), any(),
                any(Path.class), any())).thenAnswer(invocation -> {
            Path ws = invocation.getArgument(1);
            Files.createDirectories(ws.resolve("output").resolve("optimize"));
            Files.writeString(ws.resolve("output/optimize/optimize_result.json"), resultJson,
                    StandardCharsets.UTF_8);
            return new cn.rvport.backend.ai.migration.executor.ExecutorContainerResult(0, false,
                    "pi events...\nDONE", "", "pi events...\nDONE");
        });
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
