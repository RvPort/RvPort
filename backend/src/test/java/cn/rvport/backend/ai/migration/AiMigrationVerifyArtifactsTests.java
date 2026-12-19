package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.rvport.backend.agentruntime.AgentModelRuntimeConfig;
import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerResult;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerService;
import cn.rvport.backend.artifact.StoredArtifactCreateCommand;
import cn.rvport.backend.artifact.StoredArtifactOwnerType;
import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.artifact.StoredArtifactView;
import cn.rvport.backend.codexprovider.CodexProviderResolvedConfig;
import cn.rvport.backend.codexprovider.CodexProviderType;
import cn.rvport.backend.codexprovider.CodexProviderWireApi;
import cn.rvport.backend.jooq.tables.records.AgentRuntimesRecord;
import cn.rvport.backend.jooq.tables.records.ModelProfilesRecord;
import cn.rvport.backend.modelprofile.ModelProfileService;
import cn.rvport.backend.modelprofile.ModelProfileStage;
import cn.rvport.backend.task.TaskExecutionException;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.task.TaskView;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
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
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * 构建验证产物入库（计划 Task 5）：VERIFY_RESULT / VERIFY_SCAN_RESULT / VERIFY_REPORT 三类
 * artifactType 挂 AI_MIGRATION owner、owner_id=verifyRunId；报告目录缺失或为空跳过并记
 * reportSkipped；FAILED 合同路径仍入库结论文件；executor.log 不入库。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiMigrationVerifyArtifactsTests {

    /** T1 实测产物样例（rvport-verify-e2e case-t1，status=PASS），与 Runtime 测试同源。 */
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

    @TempDir
    Path workspaceRoot;

    final StoredArtifactService storage = org.mockito.Mockito.mock(StoredArtifactService.class);
    final cn.rvport.backend.artifact.StoredArtifactRepository artifactRepository =
            org.mockito.Mockito.mock(cn.rvport.backend.artifact.StoredArtifactRepository.class);
    final AiMigrationVerifyArtifacts artifacts = new AiMigrationVerifyArtifacts(storage, artifactRepository);
    final List<StoredArtifactCreateCommand> commands = new ArrayList<>();

    final ObjectMapper mapper = new ObjectMapper();
    final UUID projectId = UUID.randomUUID();
    final UUID migrationRunId = UUID.randomUUID();
    final UUID verifyRunId = UUID.randomUUID();
    final UUID taskId = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();
    final UUID attemptId = UUID.randomUUID();

    @Mock AiMigrationVerifyRepository verifyRepository;
    @Mock AiMigrationRepository migrationRepository;
    @Mock ModelProfileService models;
    @Mock ExecutorContainerService containers;
    @Mock TaskExecutionContext context;

    AiMigrationVerifyRuntime runtime;
    AiMigrationVerifyRunView verifyRun;
    AiMigrationRunView succeededRun;

    @BeforeEach
    void setUp() {
        when(storage.storeImmutable(any(), any())).thenAnswer(invocation -> {
            StoredArtifactCreateCommand command = invocation.getArgument(0);
            commands.add(command);
            return new StoredArtifactView(UUID.randomUUID(), command.projectId(), command.taskId(),
                    command.ownerType(), command.ownerId(), command.artifactType(), "bucket", "object",
                    command.contentType(), command.content().length, "sha256",
                    new java.util.LinkedHashMap<String, Object>(command.summary()), null);
        });
        // Runtime 侧走真实 AiMigrationVerifyArtifacts + mock StoredArtifactService，链路端到端钉住
        var props = AiMigrationExecutorProperties.forMode("container", workspaceRoot.toString(), null);
        runtime = new AiMigrationVerifyRuntime(verifyRepository, migrationRepository,
                new AiMigrationWorkspaceGateway(props), models, props, containers, artifacts, mapper, org.mockito.Mockito.mock(AiMigrationVerifyFixService.class),
                org.mockito.Mockito.mock(VerifyReportPublisher.class));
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
        return new AiMigrationVerifyInput(projectId, verifyRunId, migrationRunId, null);
    }

    /** 迁移 run 仓库（workspaceRoot/runs/{migrationRunId}），output/verify 子目录按需造假。 */
    private Path runWorkspace() throws IOException {
        Path repo = workspaceRoot.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo);
        // 输入合成（修订 1）：verify 主流程起容器前会合成迁移后输入，seed 必需文件
        Files.createDirectories(repo.resolve("input"));
        Files.createDirectories(repo.resolve("output"));
        Files.writeString(repo.resolve("input/scan_result.json"), "{}");
        Files.writeString(repo.resolve("output/migration_result.json"),
                "{\"entries\":[{\"id\":\"seed-1\",\"status\":\"DONE\",\"changeSummary\":\"seed\"}]}");
        return repo;
    }

    private void writeVerifyResult(Path workspace, String content) throws IOException {
        Files.createDirectories(workspace.resolve("output").resolve("verify"));
        Files.writeString(workspace.resolve("output/verify/verify_result.json"), content, StandardCharsets.UTF_8);
    }

    private void stubExecution(Path workspace, String finalLine) throws IOException, InterruptedException {
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), any(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any())).thenAnswer(invocation ->
                new ExecutorContainerResult(0, false, finalLine, "", finalLine));
    }

    // ---------- AiMigrationVerifyArtifacts 单元 ----------

    @Test
    void storesThreeArtifactsUnderAiMigrationOwnerWithVerifyRunOwner() throws Exception {
        Path repo = runWorkspace();
        writeVerifyResult(repo, T1_VERIFY_RESULT);
        Files.writeString(repo.resolve("output/verify/scan_result.json"), "{\"status\":\"DONE\"}",
                StandardCharsets.UTF_8);
        Files.createDirectories(repo.resolve("output/verify/test/rc_mix"));
        Files.writeString(repo.resolve("output/verify/test/rc_mix/report.md"), "# report\n", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("output/verify/test/rc_mix/coverage.txt"), "line 90%\n", StandardCharsets.UTF_8);

        AiMigrationVerifyArtifacts.StoredResult stored = artifacts.store(verifyRun, repo, null);

        assertThat(stored.reportSkipped()).isFalse();
        assertThat(stored.artifacts()).hasSize(3);
        assertThat(commands).extracting(StoredArtifactCreateCommand::artifactType)
                .containsExactly("VERIFY_REPORT_V1", "VERIFY_RESULT_V1", "VERIFY_SCAN_RESULT_V1");
        for (StoredArtifactCreateCommand command : commands) {
            assertThat(command.ownerType()).isEqualTo(StoredArtifactOwnerType.AI_MIGRATION);
            assertThat(command.ownerId()).isEqualTo(verifyRunId);
            assertThat(command.projectId()).isEqualTo(projectId);
            assertThat(command.taskId()).isEqualTo(taskId);
            assertThat(command.summary()).containsKey("artifactVersion");
            assertThat(command.summary().get("artifactVersion")).isEqualTo(1L);
        }
        assertThat(commands.get(1).contentType()).isEqualTo("application/json");
        assertThat(commands.get(1).extension()).isEqualTo(".json");
        assertThat(new String(commands.get(1).content(), StandardCharsets.UTF_8)).isEqualTo(T1_VERIFY_RESULT);
        assertThat(commands.get(2).contentType()).isEqualTo("application/json");
        assertThat(commands.get(2).extension()).isEqualTo(".json");
        assertThat(new String(commands.get(2).content(), StandardCharsets.UTF_8)).contains("DONE");
        assertThat(commands.get(0).contentType()).isEqualTo("application/gzip");
        assertThat(commands.get(0).extension()).isEqualTo(".tar.gz");
        // 报告包内条目相对 test/ 目录：目录条目 + 文件条目齐全（目录条目名带尾斜杠）
        try (var archive = new TarArchiveInputStream(
                new java.util.zip.GZIPInputStream(new ByteArrayInputStream(commands.get(0).content())))) {
            List<String> entryNames = new ArrayList<>();
            TarArchiveEntry entry;
            while ((entry = archive.getNextTarEntry()) != null) {
                entryNames.add(entry.getName());
            }
            assertThat(entryNames).anyMatch(name -> name.equals("rc_mix") || name.equals("rc_mix/"));
            assertThat(entryNames).contains("rc_mix/report.md", "rc_mix/coverage.txt");
        }
    }

    @Test
    void reportPackagingSkipsSymbolicLinkEntries() throws Exception {
        // review Minor 1：test/ 目录里的软链接不进包——TarArchiveEntry 读 link size 与
        // NOFOLLOW 写数据不一致会让 closeArchiveEntry 必炸；打包成功且不含该条目
        Path repo = runWorkspace();
        Files.createDirectories(repo.resolve("output/verify/test/rc_mix"));
        Files.writeString(repo.resolve("output/verify/test/rc_mix/report.md"), "# report\n",
                StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("output/verify/test/real.txt"), "payload\n", StandardCharsets.UTF_8);
        Files.createSymbolicLink(repo.resolve("output/verify/test/rc_mix/link.md"),
                Path.of("../real.txt"));

        AiMigrationVerifyArtifacts.StoredResult stored = artifacts.store(verifyRun, repo, null);

        assertThat(stored.reportSkipped()).isFalse();
        try (var archive = new TarArchiveInputStream(
                new java.util.zip.GZIPInputStream(new ByteArrayInputStream(commands.get(0).content())))) {
            List<String> entryNames = new ArrayList<>();
            TarArchiveEntry entry;
            while ((entry = archive.getNextTarEntry()) != null) {
                entryNames.add(entry.getName());
            }
            assertThat(entryNames).contains("rc_mix/report.md");
            assertThat(entryNames).noneMatch(name -> name.contains("link"));
        }
    }

    @Test
    void purgeForRetryDeletesExistingRowsForVerifyRun() {
        // review Important：复活重试清旧产物（owner=AI_MIGRATION + owner_id=verifyRunId）
        artifacts.purgeForRetry(verifyRun);
        verify(artifactRepository).deleteByOwner(StoredArtifactOwnerType.AI_MIGRATION, verifyRunId);
    }

    @Test
    void skipsReportArtifactWhenTestDirectoryMissingOrEmpty() throws Exception {
        Path repo = runWorkspace();
        writeVerifyResult(repo, T1_VERIFY_RESULT);

        AiMigrationVerifyArtifacts.StoredResult missingDir = artifacts.store(verifyRun, repo, null);

        assertThat(missingDir.reportSkipped()).isTrue();
        assertThat(missingDir.artifacts()).hasSize(1);
        assertThat(commands).extracting(StoredArtifactCreateCommand::artifactType)
                .containsExactly("VERIFY_RESULT_V1");

        commands.clear();
        Files.createDirectories(repo.resolve("output/verify/test"));

        AiMigrationVerifyArtifacts.StoredResult emptyDir = artifacts.store(verifyRun, repo, null);

        assertThat(emptyDir.reportSkipped()).isTrue();
        assertThat(emptyDir.artifacts()).hasSize(1);
        assertThat(commands).extracting(StoredArtifactCreateCommand::artifactType)
                .containsExactly("VERIFY_RESULT_V1");
    }

    @Test
    void storeResultIfPresentStoresOnlyResultFileAndNothingWhenFileMissing() throws Exception {
        // 有结论文件：仅 VERIFY_RESULT 入库；无结论文件：零入库（第二次调用用独立临时目录）
        Path repo = runWorkspace();
        writeVerifyResult(repo, "{\"status\":\"FAIL\"}");

        artifacts.storeResultIfPresent(verifyRun, repo, null);

        assertThat(commands).extracting(StoredArtifactCreateCommand::artifactType)
                .containsExactly("VERIFY_RESULT_V1");
        assertThat(new String(commands.get(0).content(), StandardCharsets.UTF_8)).contains("\"status\":\"FAIL\"");

        commands.clear();
        try (var emptyRoot = new TmpDirResource()) {
            artifacts.storeResultIfPresent(verifyRun, emptyRoot.path(), null);
            assertThat(commands).isEmpty();
        }
    }

    /** 测试内联小工具：保证第二个临时目录独立于 @TempDir 字段（避免用例间文件残留）。 */
    private static final class TmpDirResource implements AutoCloseable {
        private final Path path;

        TmpDirResource() throws IOException {
            this.path = Files.createTempDirectory("verify-artifacts-missing-");
        }

        Path path() {
            return path;
        }

        @Override
        public void close() throws IOException {
            try (var walk = Files.walk(path)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    // ---------- Runtime 接线（verify 主流程 × 产物入库） ----------

    @Test
    void verifyStoresAllThreeArtifactsOnSuccessAndOmitsReportSkippedKey() throws Exception {
        Path repo = runWorkspace();
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        stubExecution(repo, "pi events...\nDONE");
        // 容器剧本：三产物齐全
        writeVerifyResult(repo, T1_VERIFY_RESULT);
        Files.writeString(repo.resolve("output/verify/scan_result.json"), "{\"status\":\"DONE\"}",
                StandardCharsets.UTF_8);
        Files.createDirectories(repo.resolve("output/verify/test/t1"));
        Files.writeString(repo.resolve("output/verify/test/t1/report.md"), "# t1\n", StandardCharsets.UTF_8);

        runtime.verify(input(), context);

        assertThat(commands).extracting(StoredArtifactCreateCommand::artifactType)
                .containsExactly("VERIFY_REPORT_V1", "VERIFY_RESULT_V1", "VERIFY_SCAN_RESULT_V1");
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), summaryCaptor.capture());
        assertThat(summaryCaptor.getValue()).doesNotContainKey("reportSkipped");
    }

    @Test
    void verifyMarksReportSkippedInSucceededSummaryWhenTestDirectoryMissing() throws Exception {
        Path repo = runWorkspace();
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        stubExecution(repo, "DONE");
        writeVerifyResult(repo, T1_VERIFY_RESULT);

        runtime.verify(input(), context);

        assertThat(commands).extracting(StoredArtifactCreateCommand::artifactType)
                .containsExactly("VERIFY_RESULT_V1");
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass((Class) Map.class);
        verify(verifyRepository).finish(eq(verifyRunId), eq("SUCCEEDED"), summaryCaptor.capture());
        assertThat(summaryCaptor.getValue()).containsEntry("reportSkipped", true);
    }

    @Test
    void verifyStoresResultArtifactOnFailContractLine() throws Exception {
        Path repo = runWorkspace();
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        stubExecution(repo, "FAIL: REFLOW-UNRESOLVED: t1");
        // FAIL 时技能同样写了 verify_result.json → 失败路径仍入库结论文件
        writeVerifyResult(repo, "{\"status\":\"FAIL\"}");

        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("AI_MIGRATION_VERIFY_OUTPUT_INVALID"));
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"), any());
        assertThat(commands).extracting(StoredArtifactCreateCommand::artifactType)
                .containsExactly("VERIFY_RESULT_V1");
        assertThat(commands.get(0).ownerType()).isEqualTo(StoredArtifactOwnerType.AI_MIGRATION);
        assertThat(commands.get(0).ownerId()).isEqualTo(verifyRunId);
        assertThat(new String(commands.get(0).content(), StandardCharsets.UTF_8)).contains("\"status\":\"FAIL\"");
    }

    @Test
    void verifyFailedPathSkipsResultArtifactWhenFileMissing() throws Exception {
        Path repo = runWorkspace();
        when(verifyRepository.findByTaskId(taskId)).thenReturn(Optional.of(verifyRun));
        when(migrationRepository.findRun(migrationRunId)).thenReturn(Optional.of(succeededRun));
        stubExecution(repo, "FAIL: SCAN_RESULT_MISSING");

        assertThatThrownBy(() -> runtime.verify(input(), context))
                .isInstanceOfSatisfying(TaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("AI_MIGRATION_VERIFY_OUTPUT_INVALID"));
        verify(verifyRepository).finish(eq(verifyRunId), eq("FAILED"), any());
        assertThat(commands).isEmpty();
    }
}
