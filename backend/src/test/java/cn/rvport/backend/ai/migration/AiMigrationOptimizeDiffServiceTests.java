package cn.rvport.backend.ai.migration;

import cn.rvport.backend.project.ProjectAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/**
 * 性能优化 diff 预览（第③步审查）：appliedCommit 相对父提交的改动提取（修复通道 fixDiff 同构）。
 * 无落盘（appliedCommit 缺失）→ 无 diff；归属校验 404 与 getOptimization 一致。
 */
@ExtendWith(MockitoExtension.class)
class AiMigrationOptimizeDiffServiceTests {

    @Mock AiMigrationOptimizeRepository optimizeRepository;
    @Mock ProjectAccessService projectAccessService;
    @Mock AiMigrationWorkspaceGateway gateway;

    @TempDir Path tempDir;

    AiMigrationOptimizeDiffService service;
    final UUID projectId = UUID.randomUUID();
    final UUID optimizeRunId = UUID.randomUUID();
    final UUID migrationRunId = UUID.randomUUID();
    final UUID actorId = UUID.randomUUID();

    @BeforeEach
    void setUp() throws IOException {
        var props = cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties.forMode(
                "container", tempDir.toString(), null);
        gateway = new AiMigrationWorkspaceGateway(props,
                new MigrationRepoService(new MigrationRepoService.ProcessGitCli()),
                new com.fasterxml.jackson.databind.ObjectMapper());
        service = new AiMigrationOptimizeDiffService(optimizeRepository, projectAccessService, gateway,
                new MigrationRepoService(new MigrationRepoService.ProcessGitCli()));
    }

    private AiMigrationOptimizeRunView run(Map<String, Object> summary) {
        return new AiMigrationOptimizeRunView(optimizeRunId, projectId, UUID.randomUUID(), migrationRunId,
                UUID.randomUUID(), "SUCCEEDED", summary, java.time.OffsetDateTime.now(), null, null);
    }

    /** 真 git 仓库：first-init → 优化 apply 提交（改 hot.c、新增 tab.h）。返回（applyHash, 父哈希）。 */
    private String[] commitRunRepo() throws IOException, InterruptedException {
        Path repo = tempDir.resolve("runs").resolve(migrationRunId.toString());
        Files.createDirectories(repo.resolve("src"));
        Files.writeString(repo.resolve("src/hot.c"), "int hot(void){return 1;}\n");
        git(repo, "init", "-q");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "--allow-empty", "-m",
                "Save type:ai stage:end src:rvport-agent reason:agent-finish");
        String parent = git(repo, "rev-parse", "HEAD").trim();
        Files.createDirectories(repo.resolve("include"));
        Files.writeString(repo.resolve("src/hot.c"), "int hot(void){return 2;}\n");
        Files.writeString(repo.resolve("include/tab.h"), "static const int T0[]={0};\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "Save type:ai stage:end src:rvport-optimize reason:optimize-apply");
        return new String[]{git(repo, "rev-parse", "HEAD").trim(), parent};
    }

    private String git(Path repo, String... args) throws IOException, InterruptedException {
        java.util.List<String> command = new java.util.ArrayList<>();
        command.add("git");
        command.addAll(java.util.Arrays.asList(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(repo.toFile());
        builder.environment().putIfAbsent("GIT_AUTHOR_NAME", "test");
        builder.environment().putIfAbsent("GIT_AUTHOR_EMAIL", "test@test");
        builder.environment().putIfAbsent("GIT_COMMITTER_NAME", "test");
        builder.environment().putIfAbsent("GIT_COMMITTER_EMAIL", "test@test");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
        if (process.waitFor() != 0) throw new IOException("git failed: " + String.join(" ", args) + " " + output);
        return output;
    }

    @Test
    void optimizeDiffExtractsAppliedCommitChanges() throws Exception {
        String[] hashes = commitRunRepo();
        when(optimizeRepository.findRun(optimizeRunId)).thenReturn(Optional.of(
                run(Map.of("appliedCommit", hashes[0]))));
        // 归属：项目存在即可通过 requireProjectAccess（mock 放行）

        var view = service.optimizeDiff(optimizeRunId, actorId, false);

        assertThat(view.hasDiff()).isTrue();
        assertThat(view.files()).containsExactlyInAnyOrder("src/hot.c", "include/tab.h");
        assertThat(view.patch()).contains("int hot(void){return 2;}");
        assertThat(view.patch()).contains("T0[]={0}");
    }

    @Test
    void optimizeDiffWithoutAppliedCommitReturnsNoDiff() throws Exception {
        when(optimizeRepository.findRun(optimizeRunId)).thenReturn(Optional.of(run(Map.of())));

        var view = service.optimizeDiff(optimizeRunId, actorId, false);

        assertThat(view.hasDiff()).isFalse();
        assertThat(view.patch()).isNull();
    }

    @Test
    void optimizeDiffRejectsUnknownRunAs404() {
        when(optimizeRepository.findRun(optimizeRunId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.optimizeDiff(optimizeRunId, actorId, false))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_OPTIMIZE_RUN_NOT_FOUND");
    }
}
