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


    @Test
    void optimizeDiffFailsOpenToNoDiffOnRepoErrors() throws Exception {
        // fail-open 分支：appliedCommit 存在但 run 仓库目录不存在（repoPath 指向空目录）
        // → rangePatchFromParent git 失败 → noDiff（不抛）。补齐 catch 分支覆盖。
        when(optimizeRepository.findRun(optimizeRunId)).thenReturn(Optional.of(
                run(Map.of("appliedCommit", "a".repeat(40)))));
        // 不创建 runs/{migrationRunId} 仓库目录 → git 调用失败
        var view = service.optimizeDiff(optimizeRunId, actorId, false);
        assertThat(view.hasDiff()).isFalse();
    }

    @Test
    void optimizeDiffBlankPatchReturnsNoDiff() throws Exception {
        // 空 patch 分支：仓库存在且 appliedCommit 可解析，但与父提交树相同（--allow-empty 提交）→ 空 patch → noDiff
        Path gitRepo = Files.createDirectories(tempDir.resolve("runs").resolve(migrationRunId.toString()));
        var repoService = new MigrationRepoService(new MigrationRepoService.ProcessGitCli());
        repoService.initialize(gitRepo);
        Files.createDirectories(gitRepo.resolve("source"));
        Files.writeString(gitRepo.resolve("source/a.c"), "same\n");
        repoService.commit(gitRepo, "manual", "init", "rvport-init", "first-init", false);
        String parent = repoService.headHashOrThrow(gitRepo);
        // --allow-empty 的空提交：与父树相同 → patch 为空
        repoService.commit(gitRepo, "ai", "end", "rvport-optimize", "optimize-apply", true);
        String applied = repoService.headHashOrThrow(gitRepo);
        when(optimizeRepository.findRun(optimizeRunId)).thenReturn(Optional.of(
                run(Map.of("appliedCommit", applied))));

        var view = service.optimizeDiff(optimizeRunId, actorId, false);

        assertThat(view.hasDiff()).isFalse();
    }

    @Test
    void optimizeDiffToleratesNullSummaryMapAndBlankAppliedCommit() throws Exception {
        // optimizeDiff 分支：summary 为 null（键缺失形态）与 appliedCommit 为空白字符串 → 均 noDiff
        when(optimizeRepository.findRun(optimizeRunId)).thenReturn(Optional.of(run(null)));
        assertThat(service.optimizeDiff(optimizeRunId, actorId, false).hasDiff()).isFalse();
        when(optimizeRepository.findRun(optimizeRunId)).thenReturn(Optional.of(run(Map.of("appliedCommit", "  "))));
        assertThat(service.optimizeDiff(optimizeRunId, actorId, false).hasDiff()).isFalse();
    }

    @Test
    void optimizeDiffEmptyPatchFromAllowEmptyCommitReturnsNoDiff() throws Exception {
        // --allow-empty 优化提交：appliedCommit 有值但相对父提交 patch 为空 → noDiff
        Path repo = Files.createDirectories(tempDir.resolve("runs").resolve(migrationRunId.toString()));
        var repoService = new MigrationRepoService(new MigrationRepoService.ProcessGitCli());
        repoService.initialize(repo);
        Files.createDirectories(repo.resolve("source"));
        Files.writeString(repo.resolve("source/a.c"), "same\n");
        repoService.commit(repo, "manual", "init", "rvport-init", "first-init", false);
        repoService.commit(repo, "ai", "end", "rvport-optimize", "optimize-apply", true);
        String applied = repoService.headHashOrThrow(repo);
        when(optimizeRepository.findRun(optimizeRunId)).thenReturn(Optional.of(
                run(Map.of("appliedCommit", applied))));

        var view = service.optimizeDiff(optimizeRunId, actorId, false);

        assertThat(view.hasDiff()).isFalse();
    }
}
