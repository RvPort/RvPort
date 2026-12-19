package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.rvport.backend.agentruntime.AgentModelRuntimeConfig;
import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerResult;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerService;
import cn.rvport.backend.codexprovider.CodexProviderResolvedConfig;
import cn.rvport.backend.codexprovider.CodexProviderType;
import cn.rvport.backend.codexprovider.CodexProviderWireApi;
import cn.rvport.backend.jooq.tables.records.AgentRuntimesRecord;
import cn.rvport.backend.jooq.tables.records.ModelProfilesRecord;
import cn.rvport.backend.modelprofile.ModelProfileService;
import cn.rvport.backend.modelprofile.ModelProfileStage;
import cn.rvport.backend.task.TaskErrorCode;
import cn.rvport.backend.task.TaskExecutionException;
import cn.rvport.backend.task.TaskLogType;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.task.TaskView;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import static org.mockito.Mockito.mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * 构建验证运行时（AI_MIGRATION_VERIFY）：迁移 run 状态校验、技能环境注入、
 * 提示词落盘与 output/verify 隔离挂载、DONE 合同判定与 finish 回写。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiMigrationVerifyRuntimeTests {

    /** T1 实测产物样例（rvport-verify-e2e case-t1，status=PASS）。 */
    private static final String T1_VERIFY_RESULT = """
            {
              "status": "PASS",
              "partial": false,
              "targets": [
                {
                  "name": "rc_mix",
                  "entries": ["/app/source/src/rc_mix.c:1-11"],
                  "pathMode": "BENCHMARK_MISS",
                  "status": "PASS",
                  "caseStats": { "total": 6, "passed": 6, "failed": 0, "skipped": 0 },
                  "coverage": { "line": 100.0, "branch": 100.0 },
                  "artifacts": ["test/rc_mix/report.md", "test/rc_mix/coverage.txt", "test/rc_mix/run.log"],
                  "reflow": { "repaired": false, "reason": "", "files": [], "rounds": 0 }
                }
              ],
              "skipped": [],
              "scanResultUpdated": true
            }
            """;

    @Mock AiMigrationVerifyRepository verifyRepository;
    @Mock AiMigrationRepository migrationRepository;
    @Mock ModelProfileService models;
    @Mock ExecutorContainerService containers;
    @Mock TaskExecutionContext context;
    @Mock AiMigrationVerifyFixService fixService;

    @TempDir
    Path workspaceRoot;

    /** 产物入库 mock：Runtime 层只钉接线与终态次序，入库参数断言由 AiMigrationVerifyArtifactsTests 承担。 */
    final cn.rvport.backend.artifact.StoredArtifactService artifactStorage =
            org.mockito.Mockito.mock(cn.rvport.backend.artifact.StoredArtifactService.class);
    final cn.rvport.backend.artifact.StoredArtifactRepository artifactRepository =
            org.mockito.Mockito.mock(cn.rvport.backend.artifact.StoredArtifactRepository.class);

    final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    final UUID projectId = UUID.randomUUID();
    final UUID migrationRunId = UUID.randomUUID();
    final UUID verifyRunId = UUID.randomUUID();
    final UUID taskId = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();
    final UUID attemptId = UUID.randomUUID();

    AiMigrationVerifyRuntime runtime;
    AiMigrationVerifyRunView verifyRun;
    AiMigrationRunView succeededRun;

    @BeforeEach
    void setUp() {
        when(artifactStorage.storeImmutable(any(), any())).thenAnswer(invocation -> {
            var command = (cn.rvport.backend.artifact.StoredArtifactCreateCommand) invocation.getArgument(0);
            return new cn.rvport.backend.artifact.StoredArtifactView(UUID.randomUUID(), command.projectId(),
                    command.taskId(), command.ownerType(), command.ownerId(), command.artifactType(),
                    "bucket", "object", command.contentType(), command.content().length, "sha256",
                    new java.util.LinkedHashMap<String, Object>(command.summary()), null);
        });
        // 真实 AiMigrationExecutorProperties（container 模式，workspaceRoot=临时目录，宿主根缺省同根）
        var props = AiMigrationExecutorProperties.forMode("container", workspaceRoot.toString(), null);
        runtime = new AiMigrationVerifyRuntime(verifyRepository, migrationRepository,
                new AiMigrationWorkspaceGateway(props), models, props, containers,
                new AiMigrationVerifyArtifacts(artifactStorage, artifactRepository), mapper, fixService,
                mock(cn.rvport.backend.ai.migration.VerifyReportPublisher.class));
        verifyRun = new AiMigrationVerifyRunView(verifyRunId, projectId, taskId, migrationRunId, "PENDING",
                Map.of(), OffsetDateTime.now(), null, null);
        succeededRun = new AiMigrationRunView(migrationRunId, projectId, UUID.randomUUID(), null,
                UUID.randomUUID(), "SUCCEEDED", Map.of(), 0, 0, 0, 0, null, null,
                OffsetDateTime.now(), null, null);
        var task = new TaskView(taskId, projectId, "AI_MIGRATION_VERIFY", TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 3600, null, null, 0);
        when(context.task()).thenReturn(task);
        when(context.attemptId()).thenReturn(attemptId);
        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get())
                .when(context).publish(any(Supplier.class));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor))).thenReturn(config());
        // 输入合成（修订 1）：为默认 run 仓库 seed 迁移后输入（各用例可按需覆盖文件内容）
        try {
            Path defaultRepo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
            Files.createDirectories(defaultRepo.resolve("input"));
            Files.createDirectories(defaultRepo.resolve("output"));
            Files.writeString(defaultRepo.resolve("input/scan_result.json"), "{}");
            Files.writeString(defaultRepo.resolve("output/migration_result.json"),
                    "{\"entries\":[{\"id\":\"seed-1\",\"status\":\"DONE\",\"changeSummary\":\"seed\"}]}");
        } catch (IOException seedingFailure) {
            throw new IllegalStateException(seedingFailure);
        }
    }

    private AgentModelRuntimeConfig config() {
        var managed = new AgentRuntimesRecord();
        managed.setId(UUID.randomUUID());
        managed.setAgentType("OPENCODE");
        var profile = new ModelProfilesRecord();
        profile.setId(UUID.randomUUID());
        profile.setOwnerUserId(actor);
        return new AgentModelRuntimeConfig(managed, profile, new CodexProviderResolvedConfig(true, "opencode",
                CodexProviderType.OPENAI_COMPATIBLE, "http://mock.invalid/v1", "fixture-model",
                CodexProviderWireApi.CHAT, "fake-key", 10, 1800));
    }

    private AiMigrationVerifyInput input() {
        return input(null);
    }

    private AiMigrationVerifyInput input(String verifiedHead) {
        return new AiMigrationVerifyInput(projectId, verifyRunId, migrationRunId, verifiedHead);
    }

    /** 容器执行成功剧本：写 T1 样例 verify_result.json，返回 DONE 合同行。 */
    private void stubContainerSuccess() throws IOException, InterruptedException {
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any())).thenAnswer(invocation -> {
            Path ws = invocation.getArgument(1);
            Files.createDirectories(ws.resolve("output").resolve("verify"));
            Files.writeString(ws.resolve("output/verify/verify_result.json"), T1_VERIFY_RESULT, StandardCharsets.UTF_8);
            return new ExecutorContainerResult(0, false, "pi events...\nDONE", "", "pi events...\nDONE");
        });
    }

    @Test
    void verifyRejectsMigrationRunNotSucceeded() {
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(runWithStatus("RUNNING")));

        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("AI_MIGRATION_VERIFY_RUN_NOT_SUCCEEDED"));
        // 运行状态必须原样保留（PENDING），终态收敛交给任务框架兜底
        verify(verifyRepository, never()).finish(any(UUID.class), any(), any());
    }

    @Test
    void verifyInjectsSkillPathEnvironment() throws Exception {
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        stubContainerSuccess();

        runtime.verify(input(), context);

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, String>> envCaptor = ArgumentCaptor.forClass((Class) Map.class);
        ArgumentCaptor<Path> logPathCaptor = ArgumentCaptor.forClass(Path.class);
        ArgumentCaptor<Path> outputCaptor = ArgumentCaptor.forClass(Path.class);
        verify(containers).executeAttempt(eq(taskId), any(Path.class), any(Path.class), envCaptor.capture(),
                any(), any(), eq(attemptId), logPathCaptor.capture(), any(), outputCaptor.capture(),
                any(Path.class));
        // 技能切换：AI_MIGRATION_SKILL_PATH 指向 riscv-verify，凭据三键来自用户模型配置
        assertThat(envCaptor.getValue())
                .containsEntry("AI_MIGRATION_SKILL_PATH", "/root/.pi/agent/skills/riscv-verify")
                .containsEntry("MODEL", "fixture-model")
                .containsEntry("API_KEY", "fake-key")
                .containsEntry("BASE_URL", "http://mock.invalid/v1");
        // executor.log 与迁移产物隔离：落 output/verify/ 子目录
        assertThat(logPathCaptor.getValue().toString()).contains("output").contains("verify").contains("executor.log");
        // /app/output 的 bind 源指向 output/verify 子目录的宿主换算路径
        assertThat(outputCaptor.getValue()).isEqualTo(workspaceRoot.resolve("runs")
                .resolve(migrationRunId.toString()).resolve("output").resolve("verify"));
        verify(verifyRepository).markRunning(verifyRunId);
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), any());
    }

    @Test
    void verifyWritesPromptFileAndIsolatesOutputDirectory() throws Exception {
        // 造假迁移 run 仓库（git 模式 cleanup 白名单：.git/source/input + scan_result.json）
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve(".git"));
        Files.createDirectories(repo.resolve("source"));
        Files.createDirectories(repo.resolve("input"));
        Files.writeString(repo.resolve("input/scan_result.json"), "{}");
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        stubContainerSuccess();

        runtime.verify(input(), context);

        // 平台指令落在 workspace 根（与迁移 .prompt.txt 同位复用）
        assertThat(Files.readString(repo.resolve(".prompt.txt"), StandardCharsets.UTF_8)).contains("平台运行模式");
        // output/verify 隔离子目录已建
        assertThat(Files.isDirectory(repo.resolve("output").resolve("verify"))).isTrue();
    }

    @Test
    void verifyFinishSucceededOnDoneContract() throws Exception {
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        // 预置 T1 实测产物样例（status=PASS）
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        Files.writeString(repo.resolve("output/verify/verify_result.json"), T1_VERIFY_RESULT, StandardCharsets.UTF_8);
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "pi events...\nDONE", "", "pi events...\nDONE"));

        runtime.verify(input("f".repeat(40)), context);

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), summaryCaptor.capture());
        // Verdict 驱动（Task 4）：summary 承载判定结论 + 用例统计聚合
        assertThat(summaryCaptor.getValue())
                .containsEntry("verifyStatus", "PASS")
                .containsEntry("verifyPartial", false)
                .containsEntry("targetCount", 1)
                .containsEntry("passedCases", 6)
                .containsEntry("failedCases", 0)
                .containsEntry("skippedCases", 0)
                .containsEntry("reportSkipped", true) // 未造假 test/ 报告目录 → 跳过记录进 summary
                .doesNotContainKey("roundsExceeded");
        // 修订 1：发起时的 run 仓库 HEAD 指纹从任务输入透传进 summary
        assertThat(summaryCaptor.getValue()).containsEntry("verifiedHead", "f".repeat(40));
        // 修订 3：仓库非 git 布局时 headHash 为 null → summary 不写 verifyEndHead（回退口径）
        assertThat(summaryCaptor.getValue()).doesNotContainKey("verifyEndHead");
    }

    /** 修订 3：真 git 仓库下 finish 前固化 verifyEndHead 进 summary（修复区间固定终点）。 */
    @Test
    void succeededVerifyPinsVerifyEndHeadFromRepoHead() throws Exception {
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        Files.createDirectories(repo.resolve("input"));
        Files.writeString(repo.resolve("input/scan_result.json"), "{}");
        Files.writeString(repo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"seed-1\",\"status\":\"DONE\",\"changeSummary\":\"seed\"}]}");
        // 真 git 仓库：init + 初始提交（headHash 才有值）
        git(repo, "init", "-q");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "--allow-empty", "-m", "init");
        Files.writeString(repo.resolve("output/verify/verify_result.json"), T1_VERIFY_RESULT, StandardCharsets.UTF_8);
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "pi events...\nDONE", "", "pi events...\nDONE"));

        runtime.verify(input("f".repeat(40)), context);

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), summaryCaptor.capture());
        // 真 git 仓库：verifyEndHead 固化为 finish 前的仓库 HEAD（40 位哈希，非发起时的 f*40）
        assertThat(summaryCaptor.getValue()).containsEntry("verifiedHead", "f".repeat(40));
        Object endHead = summaryCaptor.getValue().get("verifyEndHead");
        assertThat(endHead).isNotNull().isNotEqualTo("f".repeat(40));
        assertThat(String.valueOf(endHead)).hasSize(40);
    }

    /** git 命令助手（临时提交身份）。 */
    private void git(Path repo, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git", "--no-pager",
                "-c", "user.name=t", "-c", "user.email=t@t"));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(repo.toFile());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        String output;
        try (var in = process.getInputStream()) {
            output = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        if (process.waitFor() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed: " + output);
        }
    }

    /** 验证成功且有修复：自动发布（VERIFY_REPAIR 通道），summary 携带 sourcePublication。 */
    @Test
    void succeededVerifyWithFixAutoPublishes() throws Exception {
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        Files.writeString(repo.resolve("output/verify/verify_result.json"), T1_VERIFY_RESULT, StandardCharsets.UTF_8);
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "pi events...\nDONE", "", "pi events...\nDONE"));
        when(fixService.autoPublishFix(verifyRunId)).thenReturn(Map.of(
                "published", Boolean.TRUE, "projectCommit", "e".repeat(40),
                "sourceRevisionId", UUID.randomUUID().toString()));

        runtime.verify(input("f".repeat(40)), context);

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), summaryCaptor.capture());
        verify(fixService).autoPublishFix(verifyRunId);
        assertThat(summaryCaptor.getValue().get("sourcePublication")).isNotNull();
    }

    /** 验证成功但发布分叉/失败：降级不抛出，run 仍 SUCCEEDED，summary 记 blocked 状态。 */
    @Test
    void divergedAutoPublishIsDowngraded() throws Exception {
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        Files.writeString(repo.resolve("output/verify/verify_result.json"), T1_VERIFY_RESULT, StandardCharsets.UTF_8);
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "pi events...\nDONE", "", "pi events...\nDONE"));
        when(fixService.autoPublishFix(verifyRunId)).thenReturn(Map.of(
                "published", Boolean.FALSE, "status", "FAST_FORWARD_BLOCKED",
                "reason", "项目工作区已前进"));

        runtime.verify(input("f".repeat(40)), context);

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), summaryCaptor.capture());
        @SuppressWarnings("unchecked")
        var publication = (Map<String, Object>) summaryCaptor.getValue().get("sourcePublication");
        assertThat(publication).containsEntry("status", "FAST_FORWARD_BLOCKED");
    }

    @Test
    void verifyFinishFailedSummaryCarriesVerifiedHeadFromInput() throws Exception {
        // 修订 1：FAILED 侧 summary 同样携带 verifiedHead（修复通道定位用，两侧一致）
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "pi events...\nFAIL: SCAN_RESULT_MISSING", "",
                        "pi events...\nFAIL: SCAN_RESULT_MISSING"));

        assertThatThrownBy(() -> runtime.verify(input("e".repeat(40)), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("AI_MIGRATION_VERIFY_OUTPUT_INVALID"));
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"), summaryCaptor.capture());
        assertThat(summaryCaptor.getValue())
                .containsEntry("verifiedHead", "e".repeat(40))
                .containsEntry("finalLine", "FAIL: SCAN_RESULT_MISSING");
        // 旧输入（无 verifiedHead 键）→ summary 键为 null，不阻塞终态回写
        org.mockito.Mockito.clearInvocations(verifyRepository);
        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOf(TaskExecutionException.class);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> legacyCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"), legacyCaptor.capture());
        assertThat(legacyCaptor.getValue()).containsEntry("verifiedHead", null);
    }

    @Test
    void verifyFinishFailedAndThrowsOnFailContractLine() throws Exception {
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "pi events...\nFAIL: SCAN_RESULT_MISSING", "",
                        "pi events...\nFAIL: SCAN_RESULT_MISSING"));

        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        // Verdict 驱动（Task 4）：errorCode 是规范化注册常量，合同行原文只进 summary
                        ex -> assertThat(ex.errorCode()).isEqualTo("AI_MIGRATION_VERIFY_OUTPUT_INVALID"));
        // 失败先落 FAILED 终态：finalLine 与 failureReason 原文进 summary
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"), summaryCaptor.capture());
        assertThat(summaryCaptor.getValue())
                .containsEntry("finalLine", "FAIL: SCAN_RESULT_MISSING")
                .containsEntry("failureReason", "FAIL: SCAN_RESULT_MISSING");
    }

    @Test
    void verifyFinishFailedOnDoneWithoutParseableResultFile() throws Exception {
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        // DONE 合同行但 verify_result.json 缺失且容器正常退出 → OUTPUT_INVALID（不可重试语义）
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "DONE", "", "DONE"));

        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("AI_MIGRATION_VERIFY_OUTPUT_INVALID"));
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"), any());
        verify(verifyRepository, never()).finish(eq(verifyRunId), eq("SUCCEEDED"), any());
    }

    @Test
    void verifyRetryRevivesFailedRunAndFinishesSucceeded() throws Exception {
        // 上次 attempt 可重试失败（如 INTERRUPTED）已把 run 落 FAILED；任务重试再入 verify。
        // Runtime 不按 run.status() 拒斥（守卫语义在 repository：markRunning FAILED→RUNNING 复活，
        // finish 的 RUNNING 守卫保持生效）——本用例钉住 Runtime 侧不额外过滤，复活链路畅通。
        var failedRun = new AiMigrationVerifyRunView(verifyRunId, projectId, taskId, migrationRunId, "FAILED",
                new java.util.LinkedHashMap<>(Map.of("failureReason", "AI_MIGRATION_VERIFY_INTERRUPTED")),
                OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now());
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(failedRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        stubContainerSuccess();

        runtime.verify(input(), context);

        verify(verifyRepository).markRunning(verifyRunId);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), summaryCaptor.capture());
        assertThat(summaryCaptor.getValue()).containsEntry("verifyStatus", "PASS");
    }

    @Test
    void verifyRetryPurgesStaleArtifactsBeforeRestoringOnRevival() throws Exception {
        // review Important：attempt1 部分入库（VERIFY_REPORT_V1 残留）→ run FAILED → 复活重跑；
        // 入库前必须清旧行，否则重写后的 tar 字节变化让 storeImmutable 每次抛
        // ARTIFACT_VERSION_CONFLICT，复活路径被入库层废掉。
        var failedRun = new AiMigrationVerifyRunView(verifyRunId, projectId, taskId, migrationRunId, "FAILED",
                new java.util.LinkedHashMap<>(Map.of("failureReason", "AI_MIGRATION_VERIFY_INTERRUPTED")),
                OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now());
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(failedRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        // 残留产物：上次 attempt 已存 VERIFY_REPORT_V1（sha256 与本次将存的不同）
        org.mockito.Mockito.when(artifactRepository.listByOwner(
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, verifyRunId))
                .thenReturn(List.of(new cn.rvport.backend.artifact.StoredArtifactView(UUID.randomUUID(),
                        projectId, taskId, cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION,
                        verifyRunId, "VERIFY_REPORT_V1", "bucket", "old-object", "application/gzip",
                        1, "stale-sha", Map.of(), null)));
        stubContainerSuccess();
        // 容器剧本补齐三产物（同 verifyStoresAllThreeArtifacts 用例）
        Files.writeString(repo.resolve("output/verify/verify_result.json"), T1_VERIFY_RESULT,
                StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("output/verify/scan_result.json"), "{\"status\":\"DONE\"}",
                StandardCharsets.UTF_8);
        Files.createDirectories(repo.resolve("output/verify/test/t1"));
        Files.writeString(repo.resolve("output/verify/test/t1/report.md"), "# t1\n", StandardCharsets.UTF_8);

        runtime.verify(input(), context);

        // 复活链：purge（清 VERIFY_REPORT_V1 旧行）在 storeImmutable 之前 → 无内容冲突，三产物齐
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(artifactRepository, artifactStorage);
        inOrder.verify(artifactRepository).deleteByOwner(
                cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, verifyRunId);
        inOrder.verify(artifactStorage, org.mockito.Mockito.times(3)).storeImmutable(any(), any());
        verify(verifyRepository).markRunning(verifyRunId);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), summaryCaptor.capture());
        assertThat(summaryCaptor.getValue()).containsEntry("verifyStatus", "PASS");
    }

    @Test
    void verifyFailsWhenArtifactStorageFails() throws Exception {
        // 产物入库失败 → SUCCEEDED 不落库（先入库后 finish），异常经统一失败链落 FAILED 再抛
        var failingStorage = org.mockito.Mockito.mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        // storeImmutable 不声明受检异常，改用 Answer 抛 IOException（调用侧 store() 声明 throws IOException）
        org.mockito.Mockito.when(failingStorage.storeImmutable(any(), any()))
                .thenAnswer(invocation -> {
                    throw new java.io.IOException("storage unavailable");
                });
        var props = AiMigrationExecutorProperties.forMode("container", workspaceRoot.toString(), null);
        var failingRuntime = new AiMigrationVerifyRuntime(verifyRepository, migrationRepository,
                new AiMigrationWorkspaceGateway(props), models, props, containers,
                new AiMigrationVerifyArtifacts(failingStorage, artifactRepository), mapper, fixService,
                mock(cn.rvport.backend.ai.migration.VerifyReportPublisher.class));
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        Files.writeString(repo.resolve("output/verify/verify_result.json"), T1_VERIFY_RESULT, StandardCharsets.UTF_8);
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "DONE", "", "DONE"));

        assertThatThrownBy(() -> failingRuntime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.HANDLER_FAILED));
        verify(verifyRepository, never()).finish(eq(verifyRunId), eq("SUCCEEDED"), any());
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"), any());
    }

    private AiMigrationRunView runWithStatus(String status) {
        return new AiMigrationRunView(migrationRunId, projectId, UUID.randomUUID(), null,
                UUID.randomUUID(), status, Map.of(), 0, 0, 0, 0, null, null,
                OffsetDateTime.now(), null, null);
    }

    /** 与 verify(input, context) 同链但跳过 mock 容器剧本：只为走到目标分支。 */
    private void stubHappyUpstream() {
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
    }

    @Test
    void verifyRejectsInvalidOrCrossProjectInput() {
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));

        // input 为 null
        assertThatThrownBy(() -> runtime.verify(null, context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.INPUT_INVALID));
        // projectId 与任务所属项目不一致
        var crossProject = new AiMigrationVerifyInput(UUID.randomUUID(), verifyRunId, migrationRunId, null);
        assertThatThrownBy(() -> runtime.verify(crossProject, context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.INPUT_INVALID));
        // projectId 为 null 同判非法
        var nullProject = new AiMigrationVerifyInput(null, verifyRunId, migrationRunId, null);
        assertThatThrownBy(() -> runtime.verify(nullProject, context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.INPUT_INVALID));
        verify(verifyRepository, never()).markRunning(any(UUID.class));
    }

    @Test
    void verifyRejectsMissingVerifyRunOrMigrationRunMismatch() {
        // run 缺失（任务迟到/重放）：RESOURCE_NOT_FOUND，且不发模型解析（同源校验在前）
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.RESOURCE_NOT_FOUND));

        // run 的 migrationRunId 与任务输入不一致：PROJECT_MISMATCH
        var foreignRun = new AiMigrationVerifyRunView(verifyRunId, projectId, taskId, UUID.randomUUID(),
                "PENDING", Map.of(), OffsetDateTime.now(), null, null);
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(foreignRun));
        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.PROJECT_MISMATCH));

        // 迁移 run 行缺失：RESOURCE_NOT_FOUND
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.RESOURCE_NOT_FOUND));
        verify(verifyRepository, never()).markRunning(any(UUID.class));
    }

    @Test
    void verifyFailsFastWhenModelStageBindingMissing() {
        stubHappyUpstream();
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor)))
                .thenThrow(new cn.rvport.backend.common.error.ApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "MODEL_PROFILE_STAGE_NOT_ASSIGNED",
                        "stage not bound"));

        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.AI_MIGRATION_MODEL_NOT_CONFIGURED));
        // 模型缺配发生在 markRunning 之前：run 留 PENDING 给任务框架收敛
        verify(verifyRepository, never()).markRunning(any(UUID.class));
    }

    @Test
    void verifyFailsFastWhenExecutorUnavailable() {
        stubHappyUpstream();
        var props = AiMigrationExecutorProperties.forMode("container", workspaceRoot.toString(), null);
        var noExecutorRuntime = new AiMigrationVerifyRuntime(verifyRepository, migrationRepository,
                new AiMigrationWorkspaceGateway(props), models, props, null,
                new AiMigrationVerifyArtifacts(artifactStorage, artifactRepository), mapper, fixService,
                mock(cn.rvport.backend.ai.migration.VerifyReportPublisher.class));
        // executorContainers == null → IOException 收口：markRunning 已发生，FAILED 终态落库再抛 HANDLER_FAILED
        assertThatThrownBy(() -> noExecutorRuntime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.HANDLER_FAILED));
        verify(verifyRepository).markRunning(verifyRunId);
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"),
                org.mockito.ArgumentMatchers.argThat(summary ->
                        "AI_MIGRATION_EXECUTOR_UNAVAILABLE".equals(summary.get("failureReason"))));
    }

    @Test
    void verifyClearsPromptDirectoryResidueBeforeWriting() throws Exception {
        stubHappyUpstream();
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        // 历史失败残留：.prompt.txt 是目录（docker bind 自动建目录），writeString 前必须清掉
        Files.createDirectories(repo.resolve(".prompt.txt").resolve("residue"));
        stubContainerSuccess();

        runtime.verify(input(), context);

        assertThat(Files.isRegularFile(repo.resolve(".prompt.txt"))).isTrue();
        assertThat(Files.readString(repo.resolve(".prompt.txt"), StandardCharsets.UTF_8))
                .contains("平台运行模式");
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), any());
    }

    @Test
    void verifyPassesNonNdjsonLinesThroughLiveSinkUntouched() throws Exception {
        stubHappyUpstream();
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        Files.writeString(repo.resolve("output/verify/verify_result.json"), T1_VERIFY_RESULT, StandardCharsets.UTF_8);
        // 混合流：非 ndjson 文本行 + ndjson 事件行；文本行由 userFacingSink 原样透传（parsed == null 分支）
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenAnswer(invocation -> {
                    java.util.function.Consumer<String> sink = invocation.getArgument(8);
                    sink.accept("plain text line (not json)");
                    sink.accept("{\"type\":\"agent_end\"}");
                    return new ExecutorContainerResult(0, false, "DONE", "", "DONE");
                });

        runtime.verify(input(), context);

        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), any());
        // 透传与 ndjson 转换都经 BatchedTaskLogSink → context.log（STDOUT）
        org.mockito.Mockito.verify(context, org.mockito.Mockito.atLeastOnce())
                .log(eq(TaskLogType.STDOUT), org.mockito.ArgumentMatchers.contains("plain text line"));
    }

    @Test
    void verifyCarriesRoundsExceededWarningIntoSucceededSummary() throws Exception {
        stubHappyUpstream();
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        // rounds=6 > 5：仍 SUCCEEDED，summary 带 roundsExceeded=true 盲区告警
        Files.writeString(repo.resolve("output/verify/verify_result.json"),
                T1_VERIFY_RESULT.replace("\"rounds\": 0", "\"rounds\": 6"), StandardCharsets.UTF_8);
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "DONE", "", "DONE"));

        runtime.verify(input(), context);

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), summaryCaptor.capture());
        assertThat(summaryCaptor.getValue()).containsEntry("roundsExceeded", true);
    }

    @Test
    void verifyFailedPathStillStoresResultArtifactWhenStorageBlowsUpQuietly() throws Exception {
        // FAIL 路径结论入库是 best-effort：storeResultIfPresent 抛 RuntimeException 不改变
        // FAILED 判定与 OUTPUT_INVALID 异常传播，仅落诊断日志行
        var blowingStorage = org.mockito.Mockito.mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        org.mockito.Mockito.when(blowingStorage.storeImmutable(any(), any()))
                .thenThrow(new IllegalStateException("object store down"));
        var props = AiMigrationExecutorProperties.forMode("container", workspaceRoot.toString(), null);
        var blowingRuntime = new AiMigrationVerifyRuntime(verifyRepository, migrationRepository,
                new AiMigrationWorkspaceGateway(props), models, props, containers,
                new AiMigrationVerifyArtifacts(blowingStorage, artifactRepository), mapper, fixService,
                mock(cn.rvport.backend.ai.migration.VerifyReportPublisher.class));
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        Files.writeString(repo.resolve("output/verify/verify_result.json"), "{\"status\":\"FAIL\"}",
                StandardCharsets.UTF_8);
        stubHappyUpstream();
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "FAIL: REFLOW-UNRESOLVED", "", "FAIL: REFLOW-UNRESOLVED"));

        assertThatThrownBy(() -> blowingRuntime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("AI_MIGRATION_VERIFY_OUTPUT_INVALID"));
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"), any());
        // 诊断行落任务日志（STDERR），含 getMessage() 原文
        org.mockito.Mockito.verify(context).log(eq(TaskLogType.STDERR),
                org.mockito.ArgumentMatchers.contains("object store down"));
    }

    @Test
    void verifyMapsIoAndInterruptionAndRuntimeFailuresToTerminalStates() throws Exception {
        // IOException 收口：FAILED 终态（failureReason=异常消息）+ HANDLER_FAILED
        stubHappyUpstream();
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenThrow(new IOException("docker daemon unreachable"));

        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.HANDLER_FAILED));
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"),
                org.mockito.ArgumentMatchers.argThat(summary ->
                        "docker daemon unreachable".equals(summary.get("failureReason"))));
        org.mockito.Mockito.verify(context).log(eq(TaskLogType.STDERR),
                org.mockito.ArgumentMatchers.startsWith("VERIFY_IO_FAILURE"));

        // InterruptedException 收口：FAILED（中文 reason）+ HANDLER_FAILED + 中断位复位
        org.mockito.Mockito.reset(verifyRepository, containers, context);
        var task = new TaskView(taskId, projectId, "AI_MIGRATION_VERIFY", TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 3600, null, null, 0);
        when(context.task()).thenReturn(task);
        when(context.attemptId()).thenReturn(attemptId);
        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get())
                .when(context).publish(any(Supplier.class));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor))).thenReturn(config());
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenThrow(new InterruptedException("worker shutting down"));

        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.HANDLER_FAILED));
        assertThat(Thread.interrupted()).isTrue(); // 复位并读取中断位
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"),
                org.mockito.ArgumentMatchers.argThat(summary ->
                        "构建验证被中断".equals(summary.get("failureReason"))));

        // RuntimeException 收口：FAILED 终态后原样上抛（不经 HANDLER_FAILED 包装）
        org.mockito.Mockito.reset(verifyRepository, containers, context);
        when(context.task()).thenReturn(task);
        when(context.attemptId()).thenReturn(attemptId);
        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get())
                .when(context).publish(any(Supplier.class));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor))).thenReturn(config());
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenThrow(new IllegalStateException("executor exploded"));

        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("executor exploded");
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"),
                org.mockito.ArgumentMatchers.argThat(summary ->
                        "executor exploded".equals(summary.get("failureReason"))));
    }

    @Test
    void verifyFinishFailedSurvivesWritebackFailureAndKeepsOriginalException() throws Exception {
        // String 版 finishFailed：markRunning 的 publish 正常放行后，回写 RuntimeException 被吞
        //（仅诊断日志），IOException 原始链照常包装为 HANDLER_FAILED 上抛
        stubHappyUpstream();
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenThrow(new IOException("db gone"));
        // 第一次 publish = markRunning 放行；其后（finishFailed 回写）抛
        java.util.concurrent.atomic.AtomicInteger publishes = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> {
            if (publishes.incrementAndGet() > 1) {
                throw new IllegalStateException("writeback down");
            }
            return ((Supplier<?>) invocation.getArgument(0)).get();
        }).when(context).publish(any(Supplier.class));

        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(TaskErrorCode.HANDLER_FAILED));
        org.mockito.Mockito.verify(context).log(eq(TaskLogType.STDERR),
                org.mockito.ArgumentMatchers.contains("AI_MIGRATION_VERIFY_FINISH_FAILED"));
        // 终态回写确实尝试过且被吞：run 没有落 FAILED（publish 抛出）
        verify(verifyRepository, never()).finish(eq(verifyRunId), eq("FAILED"), any());
    }

    @Test
    void verifyLogsExecutorOutcomeOnlyWhenThereIsOutput() throws Exception {
        stubHappyUpstream();
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        Files.writeString(repo.resolve("output/verify/verify_result.json"), T1_VERIFY_RESULT, StandardCharsets.UTF_8);
        // stdout/stderr 双 null：logExecutorOutcome 直接早退（无 [执行器输出] 行）
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, null, null, "DONE"));

        runtime.verify(input(), context);

        org.mockito.Mockito.verify(context, org.mockito.Mockito.never())
                .log(eq(TaskLogType.STDOUT), org.mockito.ArgumentMatchers.startsWith("[执行器输出]"));

        // stdout 只有空白：同样早退（isBlank 分支）
        org.mockito.Mockito.reset(context);
        var task = new TaskView(taskId, projectId, "AI_MIGRATION_VERIFY", TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 3600, null, null, 0);
        when(context.task()).thenReturn(task);
        when(context.attemptId()).thenReturn(attemptId);
        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get())
                .when(context).publish(any(Supplier.class));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor))).thenReturn(config());
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "   \n  ", "", "DONE"));

        runtime.verify(input(), context);

        org.mockito.Mockito.verify(context, org.mockito.Mockito.never())
                .log(eq(TaskLogType.STDOUT), org.mockito.ArgumentMatchers.startsWith("[执行器输出]"));

        // stdout 有内容：落一行终态统计（stdoutChars>0 分支）
        org.mockito.Mockito.reset(context);
        when(context.task()).thenReturn(task);
        when(context.attemptId()).thenReturn(attemptId);
        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get())
                .when(context).publish(any(Supplier.class));
        when(models.resolveAgentForStage(eq(ModelProfileStage.AI_MIGRATION), eq(actor))).thenReturn(config());
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "pi events...\nDONE", "", "pi events...\nDONE"));

        runtime.verify(input(), context);

        org.mockito.Mockito.verify(context).log(eq(TaskLogType.STDOUT),
                org.mockito.ArgumentMatchers.contains("stdoutChars="));
    }

    @Test
    void verifyRewritesHostWorkspacePrefixForDockerBind() throws Exception {
        // workspaceHostRoot 与容器内 workspaceRoot 不同：bind 源按前缀换算（hostWorkspace 换算分支）
        stubHappyUpstream();
        var props = AiMigrationExecutorProperties.forMode("container", workspaceRoot.toString(),
                "/host-mirror/ai-workspaces");
        var prefixedRuntime = new AiMigrationVerifyRuntime(verifyRepository, migrationRepository,
                new AiMigrationWorkspaceGateway(props), models, props, containers,
                new AiMigrationVerifyArtifacts(artifactStorage, artifactRepository), mapper, fixService,
                mock(cn.rvport.backend.ai.migration.VerifyReportPublisher.class));
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("output").resolve("verify"));
        Files.writeString(repo.resolve("output/verify/verify_result.json"), T1_VERIFY_RESULT, StandardCharsets.UTF_8);
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
                .thenReturn(new ExecutorContainerResult(0, false, "DONE", "", "DONE"));

        prefixedRuntime.verify(input(), context);

        ArgumentCaptor<Path> workspaceCaptor = ArgumentCaptor.forClass(Path.class);
        ArgumentCaptor<Path> hostCaptor = ArgumentCaptor.forClass(Path.class);
        ArgumentCaptor<Path> outputCaptor = ArgumentCaptor.forClass(Path.class);
        verify(containers).executeAttempt(eq(taskId), workspaceCaptor.capture(), hostCaptor.capture(),
                any(), any(), any(), eq(attemptId), any(Path.class), any(), outputCaptor.capture(),
                any(Path.class));
        assertThat(hostCaptor.getValue()).isEqualTo(
                Path.of("/host-mirror/ai-workspaces/runs/" + migrationRunId));
        // output/verify 同样换算
        assertThat(outputCaptor.getValue()).isEqualTo(Path.of(
                "/host-mirror/ai-workspaces/runs/" + migrationRunId + "/output/verify"));
    }


    @Test
    void privateHelpersCoverLogOutcomeHostWorkspaceAndQuietStore() throws Exception {
        // logExecutorOutcome：stdout/stderr 均空白时直接返回（无日志）；有输出时发日志
        var emptyResult = new ExecutorContainerResult(0, false, "", "", "");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                runtime, "logExecutorOutcome", context, emptyResult);
        var resultWithOutput = new ExecutorContainerResult(3, false, "some output", "", "");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                runtime, "logExecutorOutcome", context, resultWithOutput);

        // hostWorkspace：workspaceRoot == workspaceHostRoot 时原样返回
        Path nested = workspaceRoot.resolve("runs").resolve("x");
        Path host = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                runtime, "hostWorkspace", nested);
        assertThat(host).isEqualTo(nested.normalize());

        // storeResultArtifactQuietly：产物入库抛错 → 吞掉并写 STDERR 日志，不向调用方传播
        var artifactStorageFailing = mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        when(artifactStorageFailing.storeImmutable(any(), any()))
                .thenThrow(new RuntimeException("storage down"));
        var failingProps = AiMigrationExecutorProperties.forMode("container", workspaceRoot.toString(), null);
        var runtimeFailing = new AiMigrationVerifyRuntime(verifyRepository, migrationRepository,
                new AiMigrationWorkspaceGateway(failingProps), models, failingProps, containers,
                new AiMigrationVerifyArtifacts(artifactStorageFailing, artifactRepository), mapper, fixService,
                mock(VerifyReportPublisher.class));
        // 放置合同结果文件触发真实入库路径（failing storage 抛错 → quietly 吞掉）
        Path failingOut = Files.createDirectories(workspaceRoot.resolve("runs")
                .resolve(migrationRunId.toString()).resolve("output").resolve("verify"));
        Files.writeString(failingOut.resolve("verify_result.json"),
                "{\"status\":\"PASS\",\"partial\":false,\"targets\":[],\"skipped\":[]}");
        var failingOutcome = new ExecutorContainerResult(0, false, "out", "", "");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(runtimeFailing,
                "storeResultArtifactQuietly", verifyRun, workspaceRoot.resolve("runs")
                        .resolve(migrationRunId.toString()), context);
        verify(context, atLeastOnce()).log(eq(cn.rvport.backend.task.TaskLogType.STDERR),
                org.mockito.ArgumentMatchers.contains("VERIFY_RESULT_STORE_FAILURE"));
    }

    @Test
    void hostWorkspaceTranslatesRootPrefixWhenHostRootDiffers() throws Exception {
        // hostWorkspace 分支：workspaceHostRoot 与 workspaceRoot 不同 → 前缀替换
        var hostRoot = Files.createDirectories(workspaceRoot.resolve("host-root"));
        var props = AiMigrationExecutorProperties.forMode("container", workspaceRoot.toString(), hostRoot.toString());
        var runtimeHost = new AiMigrationVerifyRuntime(verifyRepository, migrationRepository,
                new AiMigrationWorkspaceGateway(props), models, props, containers,
                new AiMigrationVerifyArtifacts(artifactStorage, artifactRepository), mapper, fixService,
                mock(VerifyReportPublisher.class));
        Path nested = workspaceRoot.resolve("runs").resolve("abc");
        Path translated = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                runtimeHost, "hostWorkspace", nested);
        assertThat(translated).isEqualTo(hostRoot.resolve("runs").resolve("abc"));
    }


    @Test
    void logExecutorOutcomeToleratesNullStreamsAndHostWorkspaceReturnsNonRootPath() throws Exception {
        // logExecutorOutcome 剩余分支：stdout/stderr 均为 null（非空字符串变体之外）→ 直接 return
        var nullStreams = new ExecutorContainerResult(0, false, null, null, null);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                runtime, "logExecutorOutcome", context, nullStreams);

        // hostWorkspace 剩余分支：路径不在 workspaceRoot 下（系统临时目录）→ 原样返回
        Path outside = Files.createDirectories(Path.of("/tmp/host-ws-outside")).resolve(UUID.randomUUID().toString());
        Path translated = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                runtime, "hostWorkspace", outside);
        assertThat(translated).isEqualTo(outside);
    }


    @Test
    void logExecutorOutcomeCoversStderrOnlyVariant() throws Exception {
        // logExecutorOutcome 最后分支：stdout 空、stderr 非空（反向变体）
        var stderrOnly = new ExecutorContainerResult(1, false, "", "error trace", "");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                runtime, "logExecutorOutcome", context, stderrOnly);
        // 日志行含 stderr 长度信息（stderrChars=12 = "error trace" 长度）
        org.mockito.ArgumentCaptor<String> logCaptor =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(context, atLeastOnce()).log(eq(cn.rvport.backend.task.TaskLogType.STDOUT),
                logCaptor.capture());
        assertThat(logCaptor.getValue()).contains("stderrChars=11");
    }
}
