package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.rvport.backend.ai.migration.AiMigrationVerifyFixService.FixDiffView;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.project.ProjectAccessService;
import cn.rvport.backend.source.baseline.ManagedGitProcess;
import cn.rvport.backend.source.baseline.ManagedSourceGit;
import cn.rvport.backend.source.baseline.SourceLeaseService;
import cn.rvport.backend.source.baseline.SourcePublicationService;
import cn.rvport.backend.source.baseline.SourceRepairSession;
import cn.rvport.backend.source.baseline.SourceWorkspace;
import cn.rvport.backend.source.baseline.SourceWorkspaceRepository;
import cn.rvport.backend.task.TaskService;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.task.TaskView;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 修复通道（修订 1 切片 2）：gateway.reflowFixPatch 对真 git 仓库提取 verifiedHead..HEAD
 * 区间的修复改动；fixDiff 归属校验（404 形态与 getVerification 一致）；publishFix 的
 * patch-apply 发布链（真项目 bare 仓库 + 真 git apply + mock 编排）。
 *
 * <p>git 提交身份用 {@code -c user.name/-c user.email} 临时注入（测试无需读写全局配置）。
 */
@ExtendWith(MockitoExtension.class)
class AiMigrationVerifyFixServiceTests {

    @Mock AiMigrationVerifyRepository verifyRepository;
    @Mock ProjectAccessService projectAccessService;
    @Mock TaskService taskService;
    @Mock SourceWorkspaceRepository workspaces;
    @Mock SourceLeaseService leases;
    @Mock SourcePublicationService publications;

    @TempDir
    Path tempDir;

    AiMigrationWorkspaceGateway gateway;
    AiMigrationVerifyFixService service;
    ManagedSourceGit projectGit;
    Path projectRepo;
    UUID projectId = UUID.randomUUID();
    UUID verifyRunId = UUID.randomUUID();
    UUID migrationRunId = UUID.randomUUID();
    UUID actorId = UUID.randomUUID();
    UUID verifyTaskId = UUID.randomUUID();
    UUID taskCreatorId = UUID.randomUUID();
    String baselineCommit;

    @BeforeEach
    void setUp() throws IOException {
        gateway = newGateway();
        projectGit = new ManagedSourceGit(new ManagedGitProcess());
        projectRepo = Files.createDirectories(tempDir.resolve("project")).resolve("repository.git");
        projectGit.initialize(projectRepo);
        baselineCommit = initProjectBaseline();
        service = new AiMigrationVerifyFixService(gateway, verifyRepository, projectAccessService,
                taskService, workspaces, projectGit, leases, publications);
    }

    private AiMigrationWorkspaceGateway newGateway() {
        var props = cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties.forMode(
                "container", tempDir.toString(), null);
        return new AiMigrationWorkspaceGateway(props,
                new MigrationRepoService(new MigrationRepoService.ProcessGitCli()),
                new com.fasterxml.jackson.databind.ObjectMapper());
    }

    /** 真 git 提交链：init → 初始提交（记录 HEAD 为 verifiedHead）→ 修复提交。返回 verifiedHead。 */
    private String commitRealRepo(UUID runId) throws IOException, InterruptedException {
        Path repo = tempDir.resolve("runs").resolve(runId.toString());
        Files.createDirectories(repo);
        git(repo, "init", "-q");
        Files.writeString(repo.resolve("source.c"), "int main(){return 0;}\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "--allow-empty", "-m",
                "Save type:manual stage:init src:rvport-init reason:first-init");
        String verifiedHead = git(repo, "rev-parse", "HEAD").trim();
        // pi 在容器内的修复提交：改动文件后二次提交
        Files.writeString(repo.resolve("source.c"), "int main(){return 1;}\n");
        Files.writeString(repo.resolve("fix.txt"), "reflow fix\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "fix: reflow compile errors");
        return verifiedHead;
    }

    /**
     * 生产树布局的 run 仓库（source/ 子树）：初始提交（source/a.c=original）→ 修复提交
     * （a.c=fixed）。返回 verifiedHead——补丁路径与项目发布物化树对齐（work/source/a.c）。
     */
    private String commitRunRepoWithSourceTree(UUID runId, String original, String fixed)
            throws IOException, InterruptedException {
        Path repo = Files.createDirectories(tempDir.resolve("runs").resolve(runId.toString()));
        git(repo, "init", "-q");
        Files.createDirectories(repo.resolve("source"));
        Files.writeString(repo.resolve("source/a.c"), original);
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "--allow-empty", "-m",
                "Save type:manual stage:init src:rvport-init reason:first-init");
        String verifiedHead = git(repo, "rev-parse", "HEAD").trim();
        Files.writeString(repo.resolve("source/a.c"), fixed);
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "fix: reflow compile errors");
        return verifiedHead;
    }

    /** 项目 bare 仓库基线提交（树内容 a.c=original，与 run 仓库 source 子树一致）。 */
    private String initProjectBaseline() throws IOException {
        Path importSource = Files.createTempDirectory(tempDir, "baseline-");
        Files.createDirectories(importSource.resolve("source"));
        Files.writeString(importSource.resolve("source/a.c"), "original\n");
        return projectGit.prepare(projectRepo, importSource.resolve("source"), null,
                "初始源码基线 / Initial source baseline").commit();
    }

    /** READY 工作区记录（指向真 bare 仓库，head=基线提交）。 */
    private SourceWorkspace workspace() {
        return new SourceWorkspace(projectId, "ARCHIVE", baselineCommit, baselineCommit, baselineCommit,
                UUID.randomUUID(), UUID.randomUUID(), SourceWorkspace.State.READY, 3, 1, 2,
                projectRepo.toString());
    }

    private TaskView verifyTask() {
        return new TaskView(verifyTaskId, projectId, "AI_MIGRATION_VERIFY", TaskStatus.SUCCEEDED, 100,
                null, taskCreatorId, null, null, null, null, 3600, null, null, 0);
    }

    private AiMigrationVerifyRunView run(Map<String, Object> summary, String status) {
        return new AiMigrationVerifyRunView(verifyRunId, projectId, verifyTaskId, migrationRunId,
                status, summary, OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now());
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

    // ---------- gateway 提取（真 git） ----------

    @Test
    void reflowFixPatchExtractsCommittedFixesAfterVerifiedHead() throws Exception {
        String verifiedHead = commitRealRepo(migrationRunId);
        AiMigrationVerifyRunView run = run(Map.of("verifiedHead", verifiedHead,
                "failureReason", "FAIL: 3 cases failed"), "FAILED");

        FixDiffView view = gateway.reflowFixPatch(run);

        assertThat(view.hasFixes()).isTrue();
        assertThat(view.baseRef()).isEqualTo(verifiedHead);
        assertThat(view.headRef()).isNotEqualTo(verifiedHead).hasSize(40);
        assertThat(view.files()).containsExactlyInAnyOrder("source.c", "fix.txt");
        assertThat(view.patch()).contains("diff --git").contains("fix.txt").contains("return 1;");
        assertThat(view.reason()).isEqualTo("FAIL: 3 cases failed");
    }

    @Test
    void reflowFixPatchReportsNoFixesWhenHeadEqualsVerifiedHead() throws Exception {
        String verifiedHead = commitRealRepo(migrationRunId);
        // HEAD 回到 verifiedHead（agent 改动被还原/无新提交）
        git(tempDir.resolve("runs").resolve(migrationRunId.toString()), "reset", "-q", "--hard", verifiedHead);

        FixDiffView view = gateway.reflowFixPatch(run(Map.of("verifiedHead", verifiedHead), "FAILED"));

        assertThat(view.hasFixes()).isFalse();
        assertThat(view.baseRef()).isNull();
        assertThat(view.headRef()).isNull();
        assertThat(view.files()).isNull();
        assertThat(view.patch()).isNull();
        assertThat(view.reason()).isNull();
    }

    @Test
    void reflowFixPatchReportsNoFixesWithoutVerifiedHeadInSummary() throws Exception {
        // 旧输入/旧 run：summary 无 verifiedHead 键或值为空——无基线可比，直接判无修复
        assertThat(gateway.reflowFixPatch(run(Map.of(), "FAILED")).hasFixes()).isFalse();
        // singletonMap 允许 null 值（Map.of 不允许）——JSON 往返后 null 键的形态
        assertThat(gateway.reflowFixPatch(run(java.util.Collections.singletonMap("verifiedHead", null), "FAILED"))
                .hasFixes()).isFalse();
        assertThat(gateway.reflowFixPatch(run(Map.of("verifiedHead", ""), "FAILED")).hasFixes()).isFalse();
        assertThat(gateway.reflowFixPatch(run(Map.of("verifiedHead", "null"), "FAILED")).hasFixes()).isFalse();
        // 无修复形态的后四项全 null
        FixDiffView view = gateway.reflowFixPatch(run(Map.of(), "FAILED"));
        assertThat(view.baseRef()).isNull();
        assertThat(view.files()).isNull();
    }

    @Test
    void requireFixPatchFailsExplicitlyWhenRepositoryUnreadable() {
        // Task 3 交接约束①：发布资格判定不继承 fail-open——仓库不可用显式 409，绝不静默"无修复"
        AiMigrationVerifyRunView run = run(Map.of("verifiedHead", "a".repeat(40)), "FAILED");

        assertThatThrownBy(() -> gateway.requireFixPatch(run))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_VERIFY_FIX_UNAVAILABLE");
    }

    @Test
    void extractFixUsesFixedVerifyEndHeadRangeIgnoringLaterRepoAdvance() throws Exception {
        // 区间漂移防护：verifyEndHead 固化后，第③步优化推进仓库不改变验证修复区间
        String verifiedHead = commitRealRepo(migrationRunId);
        // 模拟验证期间的 pi 修复提交（verifyEndHead 指向它）
        Path repo = tempDir.resolve("runs").resolve(migrationRunId.toString());
        Files.writeString(repo.resolve("fix2.txt"), "second fix\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "fix: verify reflow");
        String verifyEndHead = git(repo, "rev-parse", "HEAD").trim();
        // 验证结束后，第③步优化又推进了仓库 HEAD
        Files.writeString(repo.resolve("optimize.txt"), "optimize change\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "optimize: apply hot spot tuning");

        AiMigrationVerifyRunView run = run(Map.of("verifiedHead", verifiedHead,
                "verifyEndHead", verifyEndHead), "SUCCEEDED");

        FixDiffView view = gateway.reflowFixPatch(run);

        // 区间固定为 verifiedHead..verifyEndHead，不含优化的 optimize.txt
        assertThat(view.hasFixes()).isTrue();
        assertThat(view.baseRef()).isEqualTo(verifiedHead);
        assertThat(view.headRef()).isEqualTo(verifyEndHead);
        assertThat(view.files()).containsExactlyInAnyOrder("source.c", "fix.txt", "fix2.txt");
        assertThat(view.patch()).doesNotContain("optimize.txt");
    }

    @Test
    void extractFixFallsBackToCurrentHeadWhenVerifyEndHeadMissing() throws Exception {
        // 历史兼容：旧 run 无 verifyEndHead 键，回退 verifiedHead..当前 HEAD 现行为
        String verifiedHead = commitRealRepo(migrationRunId);

        AiMigrationVerifyRunView run = run(Map.of("verifiedHead", verifiedHead), "FAILED");

        FixDiffView view = gateway.reflowFixPatch(run);
        assertThat(view.hasFixes()).isTrue();
        assertThat(view.baseRef()).isEqualTo(verifiedHead);
        assertThat(view.headRef()).isNotEqualTo(verifiedHead).hasSize(40);
    }

    @Test
    void extractFixTreatsVerifyEndHeadEqualsVerifiedHeadAsNoFix() throws Exception {
        // 验证期间 pi 未修改源码：verifyEndHead == verifiedHead → NO_FIX，
        // 即使之后优化推进了仓库也不再误判（本 bug 的复现场景）
        String verifiedHead = commitRealRepo(migrationRunId);
        AiMigrationVerifyRunView run = run(Map.of("verifiedHead", verifiedHead,
                "verifyEndHead", verifiedHead), "SUCCEEDED");

        FixDiffView view = gateway.reflowFixPatch(run);

        assertThat(view.hasFixes()).isFalse();
    }

    @Test
    void extractFixFallsBackWhenVerifyEndHeadIsNullOrUnsafe() throws Exception {
        // "null" 字符串（JSON 往返防御）→ 回退当前 HEAD 行为；unsafe ref 不在预览侧炸出，
        // 与 verifiedHead 同口径处理（fail-open 预览侧）
        String verifiedHead = commitRealRepo(migrationRunId);

        FixDiffView nullString = gateway.reflowFixPatch(run(Map.of("verifiedHead", verifiedHead,
                "verifyEndHead", "null"), "FAILED"));
        assertThat(nullString.hasFixes()).isTrue(); // 回退现行为：verifiedHead..HEAD 有修复提交
        assertThat(nullString.headRef()).isNotEqualTo(verifiedHead).hasSize(40);

        FixDiffView unsafe = gateway.reflowFixPatch(run(Map.of("verifiedHead", verifiedHead,
                "verifyEndHead", "HEAD; rm -rf"), "FAILED"));
        assertThat(unsafe.hasFixes()).isFalse(); // 预览侧 fail-open：读不出区间即无修复
    }

    @Test
    void requireFixPatchRejectsUnsafeVerifyEndHeadExplicitly() throws Exception {
        // 发布资格判定（不 fail-open）对 unsafe verifyEndHead 同样显式 409
        String verifiedHead = commitRealRepo(migrationRunId);
        AiMigrationVerifyRunView run = run(Map.of("verifiedHead", verifiedHead,
                "verifyEndHead", "HEAD; rm -rf"), "SUCCEEDED");

        assertThatThrownBy(() -> gateway.requireFixPatch(run))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_VERIFY_FIX_UNAVAILABLE");
    }

    @Test
    void requireFixPatchRejectsUnsafeVerifiedHeadBeforeGitAccess() {
        // Task 3 交接约束②：verifiedHead 入 git 前统一 requireSafeRef——损坏 summary 上的注入形态
        // 在发布通道收敛为 409 FIX_UNAVAILABLE（与仓库不可用同一显式报错口径）
        AiMigrationVerifyRunView run = run(Map.of("verifiedHead", "HEAD; rm -rf"), "FAILED");

        assertThatThrownBy(() -> gateway.requireFixPatch(run))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_VERIFY_FIX_UNAVAILABLE");
    }

    // ---------- fixDiff 编排 ----------

    @Test
    void fixDiffLoadsRunChecksProjectAccessThenDelegatesToGateway() throws Exception {
        String verifiedHead = commitRealRepo(migrationRunId);
        AiMigrationVerifyRunView run = run(Map.of("verifiedHead", verifiedHead,
                "failureReason", "FAIL: x"), "FAILED");
        when(verifyRepository.findRun(verifyRunId)).thenReturn(Optional.of(run));

        FixDiffView view = service.fixDiff(verifyRunId, actorId, false);

        assertThat(view.hasFixes()).isTrue();
        verify(projectAccessService).requireProjectAccess(projectId, actorId, false);
        verify(verifyRepository).findRun(verifyRunId);
    }

    @Test
    void fixDiffRejectsUnknownVerifyRunBeforeAccessCheck() {
        when(verifyRepository.findRun(verifyRunId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.fixDiff(verifyRunId, actorId, false))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_VERIFY_RUN_NOT_FOUND");
        verify(projectAccessService, never()).requireProjectAccess(any(), any(), anyBoolean());
    }

    @Test
    void fixDiffRejectsCrossProjectActorWithNotFound() {
        // 归属校验形态与 getVerification 一致：ProjectAccessService 抛 404（PROJECT_NOT_FOUND）
        when(verifyRepository.findRun(verifyRunId)).thenReturn(Optional.of(run(Map.of(), "FAILED")));
        when(projectAccessService.requireProjectAccess(projectId, actorId, false))
                .thenThrow(new ApiException(org.springframework.http.HttpStatus.NOT_FOUND,
                        "PROJECT_NOT_FOUND", "项目不存在"));

        assertThatThrownBy(() -> service.fixDiff(verifyRunId, actorId, false))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("PROJECT_NOT_FOUND");
        verify(verifyRepository).findRun(verifyRunId);
    }

    // ---------- publishFix（真项目仓库 + 真 git apply + mock 编排） ----------

    private void mockHappyPath(String verifiedHead, SourceWorkspace workspace) {
        when(verifyRepository.findRun(verifyRunId)).thenReturn(Optional.of(
                run(Map.of("verifiedHead", verifiedHead, "failureReason", "FAIL: build"), "SUCCEEDED")));
        when(workspaces.find(projectId)).thenReturn(Optional.of(workspace));
        when(taskService.getInternal(verifyTaskId)).thenReturn(verifyTask());
    }

    @Test
    void publishFixAppliesPatchOntoCleanHeadAndPublishes() throws Exception {
        String verifiedHead = commitRunRepoWithSourceTree(migrationRunId, "original\n", "fixed\n");
        SourceWorkspace workspace = workspace();
        mockHappyPath(verifiedHead, workspace);
        AtomicReference<String> publishedContent = new AtomicReference<>();
        AtomicReference<Path> publishedSource = new AtomicReference<>();
        SourceRepairSession claimed = new SourceRepairSession(UUID.randomUUID(), projectId, taskCreatorId,
                verifyTaskId, null, SourceRepairSession.Kind.VERIFY_REPAIR, baselineCommit, 4, 3,
                SourceRepairSession.Status.ACTIVE, OffsetDateTime.now().plusMinutes(15), "unused");
        when(leases.claimVerifyRepair(eq(projectId), eq(taskCreatorId), eq(verifyTaskId),
                eq(baselineCommit), eq(3L), any())).thenReturn(claimed);
        when(publications.publish(eq(claimed), any(), any(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(call -> {
                    // 发布入参在被服务 finally 清理前快照：物化目录 = 项目 head 树 + 修复补丁
                    publishedSource.set(call.getArgument(2));
                    publishedContent.set(Files.readString(publishedSource.get().resolve("a.c")));
                    return Map.of("status", "PUBLISHED", "commit", "c".repeat(40),
                            "sourceRevisionId", UUID.randomUUID().toString());
                });

        Map<String, Object> response = service.publishFix(verifyRunId, actorId, false);

        assertThat(response.get("published")).isEqualTo(Boolean.TRUE);
        assertThat(response.get("projectCommit")).isEqualTo("c".repeat(40));
        assertThat(response.get("sourceRevisionId")).isNotNull();
        assertThat(publishedSource.get()).isNotNull();
        assertThat(publishedSource.get().getFileName().toString()).isEqualTo("source");
        assertThat(publishedContent.get()).isEqualTo("fixed\n");
        // 幂等键：verify-fix-{verifyRunId}-{workspaceHead}
        var keyCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(publications).publish(eq(claimed), any(), any(), keyCaptor.capture(), anyString(),
                eq("AI 构建验证修复 / Verify reflow fix"), eq("Verify reflow fix"));
        assertThat(keyCaptor.getValue()).isEqualTo("verify-fix-" + verifyRunId + "-" + baselineCommit);
    }

    @Test
    void publishFixRejectsPatchConflictAsSourceWorkspaceChangedBeforeClaimingLease() throws Exception {
        // 项目 head 树与补丁基线分叉（人工编辑先行）：正向与反向预检均失败 → 409，租约未领取
        String verifiedHead = commitRunRepoWithSourceTree(migrationRunId, "original\n", "fixed\n");
        Path importSource = Files.createTempDirectory(tempDir, "diverged-");
        Files.createDirectories(importSource.resolve("source"));
        Files.writeString(importSource.resolve("source/a.c"), "manually edited\n");
        String diverged = projectGit.prepare(projectRepo, importSource.resolve("source"), baselineCommit,
                "人工编辑 / manual edit").commit();
        // 人工推进后的工作区形态：head 前进、待确认基线（BASELINE_PENDING）
        SourceWorkspace workspace = new SourceWorkspace(projectId, "ARCHIVE", baselineCommit, baselineCommit,
                diverged, UUID.randomUUID(), UUID.randomUUID(), SourceWorkspace.State.BASELINE_PENDING, 4, 1, 2,
                projectRepo.toString());
        mockHappyPath(verifiedHead, workspace);

        assertThatThrownBy(() -> service.publishFix(verifyRunId, actorId, false))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("SOURCE_WORKSPACE_CHANGED");
        verify(leases, never()).claimVerifyRepair(any(), any(), any(), any(), anyLong(), any());
        verify(publications, never()).publish(any(), any(), any(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void publishFixRejectsRunThatDidNotSucceed() {
        when(verifyRepository.findRun(verifyRunId)).thenReturn(Optional.of(
                run(Map.of("verifiedHead", "a".repeat(40)), "RUNNING")));

        assertThatThrownBy(() -> service.publishFix(verifyRunId, actorId, false))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_VERIFY_RUN_NOT_SUCCEEDED");
        verify(leases, never()).claimVerifyRepair(any(), any(), any(), any(), anyLong(), any());
    }

    @Test
    void publishFixRejectsRunWithoutFixToPublish() throws Exception {
        // HEAD == verifiedHead（无修复提交）——hasFixes=false 拒绝
        String verifiedHead = commitRunRepoWithSourceTree(migrationRunId, "original\n", "fixed\n");
        git(tempDir.resolve("runs").resolve(migrationRunId.toString()), "reset", "-q", "--hard", verifiedHead);
        when(verifyRepository.findRun(verifyRunId)).thenReturn(Optional.of(
                run(Map.of("verifiedHead", verifiedHead), "SUCCEEDED")));

        assertThatThrownBy(() -> service.publishFix(verifyRunId, actorId, false))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_VERIFY_NO_FIX_TO_PUBLISH");
        verify(workspaces, never()).find(any());
        verify(leases, never()).claimVerifyRepair(any(), any(), any(), any(), anyLong(), any());
    }

    @Test
    void publishFixReplayWithFixAlreadyInHeadReturnsIdempotentSuccessWithoutClaim() throws Exception {
        // 真实重放路径（fix round 1）：此前发布过、head 未再推进 → 正向 --check 失败但反向 --check
        // 命中（补丁已应用）→ 幂等成功（published=true + 既有 head），不领租约不重发布
        String verifiedHead = commitRunRepoWithSourceTree(migrationRunId, "original\n", "fixed\n");
        // 项目 head 已含修复内容（与补丁后状态一致）
        Path importSource = Files.createTempDirectory(tempDir, "already-fixed-");
        Files.createDirectories(importSource.resolve("source"));
        Files.writeString(importSource.resolve("source/a.c"), "fixed\n");
        String fixedHead = projectGit.prepare(projectRepo, importSource.resolve("source"), baselineCommit,
                "AI 构建验证修复 / Verify reflow fix").commit();
        SourceWorkspace workspace = new SourceWorkspace(projectId, "ARCHIVE", baselineCommit, baselineCommit,
                fixedHead, UUID.randomUUID(), UUID.randomUUID(), SourceWorkspace.State.BASELINE_PENDING, 4, 1, 2,
                projectRepo.toString());
        mockHappyPath(verifiedHead, workspace);

        Map<String, Object> response = service.publishFix(verifyRunId, actorId, false);

        assertThat(response.get("published")).isEqualTo(Boolean.TRUE);
        assertThat(response.get("projectCommit")).isEqualTo(fixedHead);
        assertThat(response.get("message")).asString().isNotBlank();
        // 幂等成功不产生任何写副作用
        verify(leases, never()).claimVerifyRepair(any(), any(), any(), any(), anyLong(), any());
        verify(publications, never()).publish(any(), any(), any(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void publishFixRejectsUnreadableRunRepositoryExplicitly() {
        // 仓库损坏/缺失：发布侧显式 409（不 fail-open 成"无修复"），租约未领取
        when(verifyRepository.findRun(verifyRunId)).thenReturn(Optional.of(
                run(Map.of("verifiedHead", "a".repeat(40)), "SUCCEEDED")));

        assertThatThrownBy(() -> service.publishFix(verifyRunId, actorId, false))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_VERIFY_FIX_UNAVAILABLE");
        verify(leases, never()).claimVerifyRepair(any(), any(), any(), any(), anyLong(), any());
    }

    // ---------- autoPublishFix（任务内收尾通道，修订 2/3） ----------

    @Test
    void autoPublishFixReturnsNoFixForMissingOrNonSucceededRun() {
        // run 缺失 / 状态非 SUCCEEDED / 无任务引用：三形态一律 NO_FIX，不触发布链
        when(verifyRepository.findRun(verifyRunId)).thenReturn(Optional.empty());
        assertThat(service.autoPublishFix(verifyRunId)).containsEntry("status", "NO_FIX");

        when(verifyRepository.findRun(verifyRunId)).thenReturn(Optional.of(
                run(Map.of("verifiedHead", "a".repeat(40)), "FAILED")));
        assertThat(service.autoPublishFix(verifyRunId)).containsEntry("status", "NO_FIX");

        assertThat(service.autoPublishFix(UUID.randomUUID())).containsEntry("status", "NO_FIX");
        verify(leases, never()).claimVerifyRepair(any(), any(), any(), any(), anyLong(), any());
    }

    @Test
    void autoPublishFixReturnsNoFixWhenFixDiffHasNoFixes() throws Exception {
        // verifyEndHead == verifiedHead（验证未修改源码）：NO_FIX，仓库未被读取即返回
        String verifiedHead = commitRealRepo(migrationRunId);
        when(verifyRepository.findRun(verifyRunId)).thenReturn(Optional.of(
                run(Map.of("verifiedHead", verifiedHead, "verifyEndHead", verifiedHead), "SUCCEEDED")));

        assertThat(service.autoPublishFix(verifyRunId)).containsEntry("status", "NO_FIX");
        verify(leases, never()).claimVerifyRepair(any(), any(), any(), any(), anyLong(), any());
        verify(publications, never()).publish(any(), any(), any(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void autoPublishFixPublishesThroughVerifyRepairAndReturnsPublished() throws Exception {
        // 有修复：走 VERIFY_REPAIR 租约 + 发布链（与 publishFix 同一 publishFixInternal 主体）
        String verifiedHead = commitRunRepoWithSourceTree(migrationRunId, "original\n", "fixed\n");
        SourceWorkspace workspace = workspace();
        mockHappyPath(verifiedHead, workspace);
        SourceRepairSession claimed = new SourceRepairSession(UUID.randomUUID(), projectId, taskCreatorId,
                verifyTaskId, null, SourceRepairSession.Kind.VERIFY_REPAIR, baselineCommit, 4, 3,
                SourceRepairSession.Status.ACTIVE, OffsetDateTime.now().plusMinutes(15), "unused");
        when(leases.claimVerifyRepair(eq(projectId), eq(taskCreatorId), eq(verifyTaskId),
                eq(baselineCommit), eq(3L), any())).thenReturn(claimed);
        when(publications.publish(eq(claimed), any(), any(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Map.of("status", "PUBLISHED", "commit", "d".repeat(40),
                        "sourceRevisionId", UUID.randomUUID().toString()));

        Map<String, Object> result = service.autoPublishFix(verifyRunId);

        assertThat(result.get("status")).isEqualTo("PUBLISHED");
        assertThat(result.get("published")).isEqualTo(Boolean.TRUE);
        assertThat(result.get("projectCommit")).isEqualTo("d".repeat(40));
        assertThat(result.get("sourceRevisionId")).isNotNull();
    }

    @Test
    void autoPublishFixDowngradesDivergenceToFastForwardBlocked() throws Exception {
        // 项目 head 与补丁基线分叉：发布链 409 → 降级 FAST_FORWARD_BLOCKED（不推翻验证结论）
        String verifiedHead = commitRunRepoWithSourceTree(migrationRunId, "original\n", "fixed\n");
        Path importSource = Files.createTempDirectory(tempDir, "diverged-auto-");
        Files.createDirectories(importSource.resolve("source"));
        Files.writeString(importSource.resolve("source/a.c"), "manually edited\n");
        String diverged = projectGit.prepare(projectRepo, importSource.resolve("source"), baselineCommit,
                "人工编辑 / manual edit").commit();
        SourceWorkspace workspace = new SourceWorkspace(projectId, "ARCHIVE", baselineCommit, baselineCommit,
                diverged, UUID.randomUUID(), UUID.randomUUID(), SourceWorkspace.State.BASELINE_PENDING, 4, 1, 2,
                projectRepo.toString());
        mockHappyPath(verifiedHead, workspace);

        Map<String, Object> result = service.autoPublishFix(verifyRunId);

        assertThat(result.get("status")).isEqualTo("FAST_FORWARD_BLOCKED");
        verify(leases, never()).claimVerifyRepair(any(), any(), any(), any(), anyLong(), any());
    }

    @Test
    void autoPublishFixDowngradesPublishFailureWithReason() throws Exception {
        // 发布服务异常：降级 PUBLISH_FAILED 并携带 reason（不推翻验证结论）
        String verifiedHead = commitRunRepoWithSourceTree(migrationRunId, "original\n", "fixed\n");
        SourceWorkspace workspace = workspace();
        mockHappyPath(verifiedHead, workspace);
        SourceRepairSession claimed = new SourceRepairSession(UUID.randomUUID(), projectId, taskCreatorId,
                verifyTaskId, null, SourceRepairSession.Kind.VERIFY_REPAIR, baselineCommit, 4, 3,
                SourceRepairSession.Status.ACTIVE, OffsetDateTime.now().plusMinutes(15), "unused");
        when(leases.claimVerifyRepair(eq(projectId), eq(taskCreatorId), eq(verifyTaskId),
                eq(baselineCommit), eq(3L), any())).thenReturn(claimed);
        when(publications.publish(eq(claimed), any(), any(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new RuntimeException("publish down"));

        Map<String, Object> result = service.autoPublishFix(verifyRunId);

        assertThat(result.get("status")).isEqualTo("PUBLISH_FAILED");
        assertThat(result.get("reason")).isEqualTo("publish down");
    }
}
