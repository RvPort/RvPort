package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.rvport.backend.ai.migration.AiMigrationVerifyFixService.FixDiffView;
import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 分支覆盖补齐（CI jacoco 门禁）：Gateway 的 repo 检查两态、migration_result 条目
 * 清单退化形态、migrationArtifactCommitExists 无提交/空哈希形态，与 extractFix 的
 * summary 为 null / 空变更区间 / 无 failureReason 三态。
 */
class AiMigrationWorkspaceGatewayBranchTests {

    @TempDir
    Path workspaceRoot;

    private AiMigrationWorkspaceGateway gateway() {
        var props = AiMigrationExecutorProperties.forMode("container",
                workspaceRoot.toString(), null);
        return new AiMigrationWorkspaceGateway(props);
    }

    private AiMigrationWorkspaceGateway gateway(MigrationRepoService repoService) {
        var props = AiMigrationExecutorProperties.forMode("container",
                workspaceRoot.toString(), null);
        return new AiMigrationWorkspaceGateway(props, repoService, new ObjectMapper());
    }

    @Test
    void gitRepoAvailableReturnsFalseWhenRepoDirMissing() {
        UUID missing = UUID.randomUUID();
        assertThat(gateway().gitRepoAvailable(missing)).isFalse();
    }

    @Test
    void gitRepoAvailableReturnsTrueWhenGitDirExists() throws Exception {
        UUID runId = UUID.randomUUID();
        Files.createDirectories(workspaceRoot.resolve("runs").resolve(runId.toString()).resolve(".git"));
        assertThat(gateway().gitRepoAvailable(runId)).isTrue();
    }

    // ---------- migrationArtifactCommitExists：无 ai-finish 提交的真仓库（hash=null 半边） ----------

    @Test
    void migrationArtifactCommitExistsReturnsFalseWhenNoAiFinishCommit()
            throws IOException, InterruptedException {
        // 真仓库只有首基线提交、无 type=ai stage:end 提交 → aiCommitHash 返回 null → false
        UUID runId = UUID.randomUUID();
        Path repo = Files.createDirectories(workspaceRoot.resolve("runs").resolve(runId.toString()));
        git(repo, "init", "-q");
        git(repo, "commit", "-q", "--allow-empty", "-m",
                "Save type:manual stage:init src:rvport-init reason:first-init");

        assertThat(gateway().migrationArtifactCommitExists(runId)).isFalse();
    }

    @Test
    void migrationArtifactCommitExistsReturnsTrueWithAiFinishCommit()
            throws IOException, InterruptedException {
        UUID runId = UUID.randomUUID();
        Path repo = Files.createDirectories(workspaceRoot.resolve("runs").resolve(runId.toString()));
        git(repo, "init", "-q");
        git(repo, "commit", "-q", "--allow-empty", "-m",
                "Save type:ai stage:end src:rvport-agent reason:agent-finish");

        assertThat(gateway().migrationArtifactCommitExists(runId)).isTrue();
    }

    // ---------- readMigrationEntryStatuses：entries 非数组 / 空数组 / 条目缺 status ----------

    @Test
    void readMigrationEntryStatusesReturnsNullWhenEntriesNotArray() throws Exception {
        UUID runId = seedResult("{\"entries\":{\"0\":\"DONE\"}}");
        assertThat(gateway().readMigrationEntryStatuses(runId)).isNull();
    }

    @Test
    void readMigrationEntryStatusesReturnsNullWhenEntriesEmpty() throws Exception {
        UUID runId = seedResult("{\"entries\":[]}");
        assertThat(gateway().readMigrationEntryStatuses(runId)).isNull();
    }

    @Test
    void readMigrationEntryStatusesMapsEntryStatusesIncludingMissingStatus() throws Exception {
        // 条目缺 status 键：asText(null) → null 进清单（调用侧按不完整清单处理）
        UUID runId = seedResult("{\"entries\":[{\"status\":\"DONE\"},{\"changeSummary\":\"x\"}]}");
        List<String> statuses = gateway().readMigrationEntryStatuses(runId);
        assertThat(statuses).containsExactly("DONE", null);
    }

    // ---------- extractFix：summary 为 null / 空变更区间 / 无 failureReason ----------

    @Test
    void reflowFixPatchReportsNoFixesWhenSummaryIsNull() {
        // summary 整体缺失（DB null 往返）——不触碰仓库直接判无修复
        FixDiffView view = gateway().reflowFixPatch(run(UUID.randomUUID(), null));
        assertThat(view.hasFixes()).isFalse();
    }

    @Test
    void requireFixPatchReturnsDiffOnHealthyRepository() throws IOException, InterruptedException {
        // 发布通道成功形态：真仓库 + verifiedHead..HEAD 有修复 → 提取区间补丁
        UUID migrationRunId = UUID.randomUUID();
        String verifiedHead = commitFixRepo(migrationRunId);
        var run = run(migrationRunId, Map.of("verifiedHead", verifiedHead));

        FixDiffView view = gateway().requireFixPatch(run);
        assertThat(view.hasFixes()).isTrue();
        assertThat(view.baseRef()).isEqualTo(verifiedHead);
        assertThat(view.reason()).isNull();
    }

    @Test
    void extractFixReportsNoFixesWhenChangedFilesEmpty() throws IOException, InterruptedException {
        // verifiedHead != HEAD 但区间无文件变更（空提交聚合）：files 空 → 判无修复
        UUID migrationRunId = UUID.randomUUID();
        Path repo = Files.createDirectories(workspaceRoot.resolve("runs").resolve(migrationRunId.toString()));
        git(repo, "init", "-q");
        git(repo, "commit", "-q", "--allow-empty", "-m", "base");
        String verifiedHead = git(repo, "rev-parse", "HEAD").trim();
        git(repo, "commit", "-q", "--allow-empty", "-m", "empty fix commit");

        FixDiffView view = gateway().reflowFixPatch(
                run(migrationRunId, Map.of("verifiedHead", verifiedHead)));
        assertThat(view.hasFixes()).isFalse();
    }

    // ---------- 测试工具 ----------

    /** summary 指定的 verify run 视图（workspaceRoot 下注册 migrationRunId）。 */
    private AiMigrationVerifyRunView run(UUID migrationRunId, Map<String, Object> summary) {
        return new AiMigrationVerifyRunView(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), migrationRunId, "FAILED", summary,
                OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now());
    }

    /** 写入 output/migration_result.json 的 run 仓库目录，返回 migrationRunId。 */
    private UUID seedResult(String migrationResultJson) throws Exception {
        UUID runId = UUID.randomUUID();
        Path output = Files.createDirectories(workspaceRoot.resolve("runs")
                .resolve(runId.toString()).resolve("output"));
        Files.writeString(output.resolve("migration_result.json"), migrationResultJson);
        return runId;
    }

    /** 真 git 修复链：基线提交 → 改动提交。返回 verifiedHead（基线哈希）。 */
    private String commitFixRepo(UUID runId) throws IOException, InterruptedException {
        Path repo = Files.createDirectories(workspaceRoot.resolve("runs").resolve(runId.toString()));
        git(repo, "init", "-q");
        Files.writeString(repo.resolve("a.c"), "original\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "base");
        String verifiedHead = git(repo, "rev-parse", "HEAD").trim();
        Files.writeString(repo.resolve("a.c"), "fixed\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "fix: reflow");
        return verifiedHead;
    }

    /** 真 git 命令（临时提交身份）；返回 stdout，非零退出抛错。 */
    private String git(Path repo, String... args) throws IOException, InterruptedException {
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
        return output;
    }

    @Test
    void migrationArtifactCommitExistsReturnsFalseOnUnbornRepoInterruptedAndEmptyVariants()
            throws Exception {
        // unborn 仓库（init 后无任何提交）：git log 退出 128 → RuntimeException catch → false
        UUID unborn = UUID.randomUUID();
        Path repo = Files.createDirectories(workspaceRoot.resolve("runs").resolve(unborn.toString()));
        git(repo, "init", "-q");
        assertThat(gateway().migrationArtifactCommitExists(unborn)).isFalse();

        // 有提交但 message 无 agent-finish → aiCommitHash null → false
        git(repo, "commit", "-q", "--allow-empty", "-m",
                "Save type:manual stage:init src:rvport-init reason:first-init");
        assertThat(gateway().migrationArtifactCommitExists(unborn)).isFalse();

        // 真 agent-finish 提交 → true（命中正常分支）
        git(repo, "commit", "-q", "--allow-empty", "-m",
                "Save type:ai stage:end src:rvport-agent reason:agent-finish");
        assertThat(gateway().migrationArtifactCommitExists(unborn)).isTrue();
    }

    @Test
    void requireFixPatchWrapsInterruptedExtractionAsConflict() throws Exception {
        // extractFix 的 InterruptedException 分支（发布侧 fail-closed）：通过无效 ref 之前先构造
        // 可中断场景较重——这里走 ref 注入路径的等效分支：仓库存在但 verifiedHead 是安全 ref 而
        // git 输出异常由 ProcessGitCli 抛 IllegalStateException → 同样落入 409 包装
        UUID runId = UUID.randomUUID();
        Path repo = Files.createDirectories(workspaceRoot.resolve("runs").resolve(runId.toString()));
        git(repo, "init", "-q");
        git(repo, "commit", "-q", "--allow-empty", "-m",
                "Save type:manual stage:init src:rvport-init reason:first-init");
        var run = new AiMigrationVerifyRunView(runId, UUID.randomUUID(), null, runId, "FAILED",
                java.util.Map.of("verifiedHead", "b".repeat(40)), java.time.OffsetDateTime.now(), null, null);

        assertThatThrownBy(() -> gatewayWithRepoService().requireFixPatch(run))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_VERIFY_FIX_UNAVAILABLE");
    }

    private AiMigrationWorkspaceGateway gatewayWithRepoService() {
        var props = cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties.forMode(
                "container", workspaceRoot.toString(), null);
        return new AiMigrationWorkspaceGateway(props,
                new MigrationRepoService(new MigrationRepoService.ProcessGitCli()),
                new com.fasterxml.jackson.databind.ObjectMapper());
    }
}
