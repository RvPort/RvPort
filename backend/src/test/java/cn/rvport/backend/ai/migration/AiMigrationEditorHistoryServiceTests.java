package cn.rvport.backend.ai.migration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 编辑修复结果（editor）HistoryService 方法测试：真实 git 仓库驱动。 */
class AiMigrationEditorHistoryServiceTests {

    @TempDir
    Path tempDir;

    private final cn.rvport.backend.project.ProjectAccessService access =
            mock(cn.rvport.backend.project.ProjectAccessService.class);
    private final MigrationStatusWriter statusWriter = mock(MigrationStatusWriter.class);
    private final AiMigrationRepository repository = mock(AiMigrationRepository.class);
    private final cn.rvport.backend.source.baseline.SourceWorkspaceRepository workspaces =
            mock(cn.rvport.backend.source.baseline.SourceWorkspaceRepository.class);
    private final cn.rvport.backend.source.baseline.ManagedSourceGit projectGit =
            mock(cn.rvport.backend.source.baseline.ManagedSourceGit.class);
    private final cn.rvport.backend.source.baseline.SourceLeaseService leases =
            mock(cn.rvport.backend.source.baseline.SourceLeaseService.class);
    private final cn.rvport.backend.source.baseline.SourcePublicationService publications =
            mock(cn.rvport.backend.source.baseline.SourcePublicationService.class);
    private Path projectRepoPath;

    private AiMigrationHistoryService service;
    private MigrationRepoService repo;
    private Path repoPath;
    private final UUID runId = UUID.randomUUID();
    private final UUID project = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private String baselineCommit;
    private String aiCommit;
    private String saveBaseCommit;

    @BeforeEach
    void initRepoAndService() throws Exception {
        repo = new MigrationRepoService(new MigrationRepoService.ProcessGitCli());
        repoPath = tempDir.resolve("runs").resolve(runId.toString());
        Files.createDirectories(repoPath);
        repo.initialize(repoPath);
        Files.createDirectories(repoPath.resolve("source"));
        Files.writeString(repoPath.resolve("source/a.c"), "original a\noriginal b\n");
        baselineCommit = repo.commit(repoPath, "manual", "init", "rvport-init", "first-init", false);
        // 模拟 AI 迁移：改 a.c + 新增 b.c，打 agent-start 与 agent-finish 提交
        Files.writeString(repoPath.resolve("source/a.c"), "migrated a\noriginal b\n");
        Files.writeString(repoPath.resolve("source/b.c"), "migrated b\n");
        repo.commit(repoPath, "ai", "start", "rvport-agent", "agent-start", false);
        repo.commit(repoPath, "ai", "end", "rvport-agent", "agent-finish", true);
        aiCommit = repo.headHashOrThrow(repoPath);

        var runView = new AiMigrationRunView(runId, project, null, null, null, "SUCCEEDED",
                Map.of(), 3, 3, 0, 0, null, null, null, null, null);
        when(repository.findRun(runId)).thenReturn(Optional.of(runView));

        repo = new MigrationRepoService(new MigrationRepoService.ProcessGitCli());
        service = new AiMigrationHistoryService(repository, repo, access, statusWriter, null,
                workspaces, projectGit, leases, publications);
        // workspaceRoot 注入到 tempDir（repoPathOf 用它定位 runs/{runId}）
        service.initWorkspaceRootForTest(new cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties(
                "container", "rvport-ai-executor:local", "rvport-ai-skills", java.time.Duration.ofHours(2),
                1, "https://github.com/zte-riscv/rvport-skills.git", "master",
                "/var/lib/rvport/ai-skills", "", tempDir.toString(), tempDir.toString()));

        // 项目工作区夹具（真实 git 仓库，模拟项目级；默认桩：存在且 head 树同运行仓库 base）
        projectRepoPath = tempDir.resolve("project-ws").resolve("repository.git");
        Files.createDirectories(projectRepoPath.getParent());
        var projectRepoService = new MigrationRepoService(new MigrationRepoService.ProcessGitCli());
        projectRepoService.initialize(projectRepoPath);
        Files.createDirectories(projectRepoPath.resolve("source"));
        Files.writeString(projectRepoPath.resolve("source/a.c"), "migrated a\noriginal b\n");
        Files.writeString(projectRepoPath.resolve("source/b.c"), "migrated b\n");
        String projectHead = projectRepoService.commit(projectRepoPath, "manual", "init", "rvport-init", "first-init", false);
        when(workspaces.find(project)).thenReturn(java.util.Optional.of(new cn.rvport.backend.source.baseline.SourceWorkspace(
                project, "ARCHIVE", projectHead, projectHead, projectHead,
                UUID.randomUUID(), UUID.randomUUID(),
                cn.rvport.backend.source.baseline.SourceWorkspace.State.READY, 1, 1, 0,
                projectRepoPath.toString())));
        // 默认桩：同树（快进通过）。分叉判定 = aiCommit 子树 SHA（真实 git）vs projectGit.tree 返回值。
        // projectGit.tree 用 thenAnswer 动态返回真实 aiCommit 子树 → 默认快进通过。
        when(projectGit.prepare(any(), any(), any(), any()))
                .thenReturn(new cn.rvport.backend.source.baseline.ManagedSourceGit.Prepared("1".repeat(40), "t1", true));
        when(projectGit.tree(any(), any())).thenAnswer(call -> {
            // 与 saveEdits 内的 aiCommit 子树读取同一提交（agent-finish），编辑不影响它 → "同树"成立
            return repo.gitRead(repoPath, "rev-parse", aiCommit + ":source").trim();
        });
    }

    @Test
    void editorWorkspaceExposesAiCommitHeadAndFiles() throws Exception {
        var ws = service.editorWorkspace(runId, actor, false);
        assertThat(ws.get("aiCommit")).isEqualTo(aiCommit);
        assertThat(ws.get("head")).isEqualTo(aiCommit);
        assertThat((List<?>) ws.get("files")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.list(String.class))
                .contains("source/a.c", "source/b.c");
    }

    @Test
    void editorFileReadsContentAtRef() throws Exception {
        var content = service.editorFile(runId, actor, false, aiCommit, "source/a.c");
        assertThat(content).contains("migrated a");
    }

    @Test
    void editorFileRejectsUnsafePath() {
        assertThatThrownBy(() -> service.editorFile(runId, actor, false, aiCommit, "../escape"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.editorFile(runId, actor, false, aiCommit, "/abs"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void saveEditsWritesFilesAndCommitsManually() throws Exception {
        var result = service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c", "content", "manually edited a")));

        assertThat(result.get("baseCommit")).isEqualTo(aiCommit);
        assertThat(result.get("commit")).isNotEqualTo(aiCommit);
        // 发布段走默认同树桩：published=true（发布管线桩已接管）
        assertThat(result.get("published")).isEqualTo("true");
        // 文件内容已写入
        assertThat(Files.readString(repoPath.resolve("source").resolve("a.c")))
                .contains("manually edited a");
        // 提交历史含 manual 编辑提交
        var history = service.history(runId, actor, false);
        assertThat(history).anyMatch(h -> "manual".equals(h.type()) && h.current());
    }

    /** 在项目仓库打一个第三方提交并返回新 HEAD（分叉夹具辅助）。 */
    private String projectRepoServiceCommit() throws Exception {
        var projectRepoService = new MigrationRepoService(new MigrationRepoService.ProcessGitCli());
        return projectRepoService.commit(projectRepoPath, "marker", "marker", "rvport-boundary", "first-init", true);
    }

    @Test
    void saveEditsRejectsStaleBaseCommit() throws Exception {
        // 第一次保存推进 HEAD
        service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c", "content", "v1")));
        String newHead = repo.headHashOrThrow(repoPath);
        // 第二次仍用旧 baseCommit → 冲突
        var conflict = assertThatThrownBy(() -> service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c", "content", "v2"))))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .actual();
        assertThat(((cn.rvport.backend.common.error.ApiException) conflict).code())
                .isEqualTo("AI_MIGRATION_EDITOR_CONFLICT");
    }

    @Test
    void editorPatchReturnsCommitDiff() throws Exception {
        var save = service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c", "content", "patched content")));
        var patch = service.editorPatch(runId, actor, false, String.valueOf(save.get("commit")));
        assertThat(patch).contains("a/source/a.c").contains("patched content");
    }

    @Test
    void saveEditsRejectsEmptyEditSet() {
        assertThatThrownBy(() -> service.saveEdits(runId, actor, false, aiCommit, List.of()))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .hasMessageContaining("编辑条目为空");
    }

    @Test
    void saveEditsRejectsPathEscape() {
        assertThatThrownBy(() -> service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "../escape.c", "content", "x"))))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .hasMessageContaining("编辑路径非法");
    }

    @Test
    void saveEditsRejectsNullBaseCommit() {
        // baseCommit == null 半边（340 行）→ 乐观锁冲突
        assertThatThrownBy(() -> service.saveEdits(runId, actor, false, null,
                List.of(Map.of("path", "source/a.c", "content", "x"))))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .hasMessageContaining("工作区已变化");
    }

    @Test
    void saveEditsRejectsDivergedProjectHeadAndKeepsRunCommit() throws Exception {
        // 分叉：项目 head 被第三方推进（新增文件 + 新提交），与运行仓库编辑后树不同
        Files.writeString(projectRepoPath.resolve("source/third.c"), "someone else pushed\n");
        String newHead = projectRepoServiceCommit();
        when(workspaces.find(project)).thenReturn(java.util.Optional.of(new cn.rvport.backend.source.baseline.SourceWorkspace(
                project, "ARCHIVE", newHead, newHead, newHead,
                UUID.randomUUID(), UUID.randomUUID(),
                cn.rvport.backend.source.baseline.SourceWorkspace.State.READY, 2, 1, 0,
                projectRepoPath.toString())));
        // 分叉下 projectGit.tree 返回与真实 aiCommit 子树不同的值（覆盖默认动态桩）
        when(projectGit.tree(any(), any())).thenReturn("t2-diverged");

        var result = service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c", "content", "edited a\n")));

        // 分叉：不发布（published=false），但运行仓库 manual 提交保留、响应带 runHead 供续传
        assertThat(result.get("published")).isEqualTo("false");
        assertThat(result.get("runHead")).isNotNull();
        assertThat(repo.headHashOrThrow(repoPath)).isEqualTo(result.get("runHead"));
        var history = service.history(runId, actor, false);
        assertThat(history).anyMatch(h -> "manual".equals(h.type()) && h.current());
    }

    @Test
    void saveEditsRejectsWhenProjectWorkspaceMissing() {
        when(workspaces.find(project)).thenReturn(java.util.Optional.empty());
        assertThatThrownBy(() -> service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c", "content", "x\n"))))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .extracting("code").isEqualTo("SOURCE_WORKSPACE_UNINITIALIZED");
    }

    @Test
    void saveEditsPublishesManualCommitToProjectWorkspace() throws Exception {
        // 快进通过（默认桩同树）→ claimManual + publish 被调用，响应带 published=true
        var session = new cn.rvport.backend.source.baseline.SourceRepairSession(
                UUID.randomUUID(), project, actor, null, null,
                cn.rvport.backend.source.baseline.SourceRepairSession.Kind.MANUAL_REPAIR,
                "2".repeat(40), 2, 1,
                cn.rvport.backend.source.baseline.SourceRepairSession.Status.ACTIVE,
                java.time.OffsetDateTime.now().plusMinutes(15),
                tempDir.resolve("candidate").toString());
        when(leases.claimManual(any(), any(), any(), org.mockito.ArgumentMatchers.anyLong(), any()))
                .thenReturn(session);
        when(publications.publish(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Map.of("status", "PUBLISHED", "commit", "p".repeat(40),
                        "sourceRevisionId", UUID.randomUUID().toString(),
                        "workspaceVersion", 2L, "operationId", UUID.randomUUID().toString(),
                        "state", "BASELINE_PENDING"));

        var result = service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c", "content", "edited a\n")));

        assertThat(result.get("published")).isEqualTo("true");
        assertThat(result.get("projectCommit")).isEqualTo("p".repeat(40));
        assertThat(result).containsKey("sourceRevisionId");
        // publish 收到 manual 会话；幂等 key 含 runId
        org.mockito.Mockito.verify(publications).publish(org.mockito.ArgumentMatchers.eq(session),
                any(), any(), org.mockito.ArgumentMatchers.contains(runId.toString()),
                any(), any(), any());
    }

    @Test
    void saveEditsPublishesWhenProjectHeadMatchesLaterRunCommitTree() throws Exception {
        // 三步走完形态（verifyEndHead 同族 bug 回归）：项目 head 树不等于 aiCommit 子树（迁移完成树），
        // 但等于 run 仓库中某次后续提交（如 optimize-apply / editor-save 链上的提交）的 source 子树
        // ——说明项目 head 来自本 run 的发布 → 编辑是合法快进，应发布而非误判分叉。
        // 构造：迁移完成后追加一次 optimize-apply 提交（b.c 内容改），项目 head 树动态桩返回该提交子树。
        Files.writeString(repoPath.resolve("source/b.c"), "optimized b\n");
        repo.commit(repoPath, "ai", "end", "rvport-optimize", "optimize-apply", false);
        String optimizeCommit = repo.headHashOrThrow(repoPath);
        String optimizeTree = repo.gitRead(repoPath, "rev-parse", optimizeCommit + ":source").trim();
        // 项目 head 树 = 优化提交树（真实发布语义：项目内容 == 上一次发布的 run 提交内容）
        when(projectGit.tree(any(), any())).thenReturn(optimizeTree);

        var session = new cn.rvport.backend.source.baseline.SourceRepairSession(
                UUID.randomUUID(), project, actor, null, null,
                cn.rvport.backend.source.baseline.SourceRepairSession.Kind.MANUAL_REPAIR,
                optimizeTree, 3, 2,
                cn.rvport.backend.source.baseline.SourceRepairSession.Status.ACTIVE,
                java.time.OffsetDateTime.now().plusMinutes(15),
                tempDir.resolve("candidate-3step").toString());
        when(leases.claimManual(any(), any(), any(), org.mockito.ArgumentMatchers.anyLong(), any()))
                .thenReturn(session);
        when(publications.publish(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Map.of("status", "PUBLISHED", "commit", "q".repeat(40),
                        "sourceRevisionId", UUID.randomUUID().toString()));

        var result = service.saveEdits(runId, actor, false, optimizeCommit,
                List.of(Map.of("path", "source/a.c", "content", "edited after optimize\n")));

        assertThat(result.get("published")).isEqualTo("true");
        assertThat(result.get("projectCommit")).isEqualTo("q".repeat(40));
    }

    @Test
    void saveEditsRejectsWhenProjectHeadTreeMatchesNoRunCommit() throws Exception {
        // 真分叉：项目 head 树在 run 仓库任何提交中都找不到（外部推进）→ 不发布
        when(projectGit.tree(any(), any())).thenReturn("t-foreign-tree");
        // 打一个真实提交让 reflog 有内容（判定遍历走真 git）
        service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c", "content", "will not publish\n")));
        // 上面那次因分叉保留 commit；再次编辑仍分叉
        var result = service.saveEdits(runId, actor, false, repo.headHashOrThrow(repoPath),
                List.of(Map.of("path", "source/a.c", "content", "second try\n")));

        assertThat(result.get("published")).isEqualTo("false");
        assertThat(result.get("runHead")).isNotNull();
    }

    @Test
    void saveEditsNoChangesStillSucceedsAndReportsPublished() throws Exception {
        // publish 返回 NO_CHANGES：请求成功、published=true，无 projectCommit 推进断言
        when(leases.claimManual(any(), any(), any(), org.mockito.ArgumentMatchers.anyLong(), any())).thenReturn(
                new cn.rvport.backend.source.baseline.SourceRepairSession(
                        UUID.randomUUID(), project, actor, null, null,
                        cn.rvport.backend.source.baseline.SourceRepairSession.Kind.MANUAL_REPAIR,
                        "2".repeat(40), 2, 1,
                        cn.rvport.backend.source.baseline.SourceRepairSession.Status.ACTIVE,
                        java.time.OffsetDateTime.now().plusMinutes(15), tempDir.resolve("c2").toString()));
        when(publications.publish(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Map.of("status", "NO_CHANGES", "commit", "0".repeat(40),
                        "sourceRevisionId", UUID.randomUUID().toString(), "workspaceVersion", 2L,
                        "operationId", UUID.randomUUID().toString(), "state", "READY"));

        var result = service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c", "content", "migrated a\noriginal b\n")));

        assertThat(result.get("published")).isEqualTo("true");
        org.mockito.Mockito.verify(publications).publish(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void saveEditsRejectsChangeMissingPathOrContent() {
        // change 缺 path / 缺 content 半边（373 行 2 条）
        assertThatThrownBy(() -> service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("content", "only-content"))))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .hasMessageContaining("缺少 path 或 content");
        assertThatThrownBy(() -> service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c"))))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .hasMessageContaining("缺少 path 或 content");
    }

    @Test
    void saveEditsRejectsPathResolvingToRepoRootItself() {
        // target.equals(repoRoot) 半边（364 行）：path 为 "." → 归一化后等于仓库根
        assertThatThrownBy(() -> service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", ".", "content", "x"))))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .hasMessageContaining("编辑路径非法");
    }

    @Test
    void repoFileReadsAndRejectsPathAndScopeViolations() throws Exception {
        // repoFile 分支：正常读取 source/ 文件；空白路径、.. 逃逸、非 source/baseline 范围、运行合同目录逐个拒绝
        assertThat(service.repoFile(runId, "source/a.c", aiCommit, actor, false)).contains("migrated a");
        // baseline 读取分支：fixture 无 baseline/ 文件 → 404 FILE_NOT_FOUND（同不存在文件分支）
        assertThatThrownBy(() -> service.repoFile(runId, "  ", aiCommit, actor, false))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        assertThatThrownBy(() -> service.repoFile(runId, "../escape.c", aiCommit, actor, false))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
        assertThatThrownBy(() -> service.repoFile(runId, "input/items.json", aiCommit, actor, false))
                .extracting("code").isEqualTo("AI_MIGRATION_FILE_PATH_UNSAFE");
        assertThatThrownBy(() -> service.repoFile(runId, "output/result.json", aiCommit, actor, false))
                .extracting("code").isEqualTo("AI_MIGRATION_FILE_PATH_UNSAFE");
        // 不存在的文件 → 404 FILE_NOT_FOUND
        assertThatThrownBy(() -> service.repoFile(runId, "source/ghost.c", aiCommit, actor, false))
                .extracting("code").isEqualTo("AI_MIGRATION_FILE_NOT_FOUND");
    }

    @Test
    void editorWorkspaceRejectsRepositoryWithoutGitLayout() throws Exception {
        // 无 .git 布局的 run 仓库 → requireRepository 冲突
        var bareRun = java.util.Optional.of(new AiMigrationRunView(
                UUID.randomUUID(), project, null, null, null, "SUCCEEDED", java.util.Map.of(),
                0, 0, 0, 0, null, null, null, null, null));
        // 直接构造无 git 的仓库目录
        Path noGit = Files.createDirectories(tempDir.resolve("runs").resolve(UUID.randomUUID().toString()));
        // editorWorkspace 用 locate(runId)，runId 固定 → repoPath 固定；改用不存在 runId 会 404。
        // 用现有 runId 但删除 .git 触发 requireRepository：
        java.nio.file.Files.move(repoPath.resolve(".git"), tempDir.resolve("moved-git"));
        assertThatThrownBy(() -> service.editorWorkspace(runId, actor, false))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class);
    }

    @Test
    void historyReturnsEntriesWithCurrentFlag() throws Exception {
        // history 分支：reflog 解析后条目带 current 标记（agent-finish 为最新 current）
        var history = service.history(runId, actor, false);
        assertThat(history).isNotEmpty();
        assertThat(history).anyMatch(h -> h.current());
        assertThat(history).anyMatch(h -> "ai".equals(h.type()));
    }

    @Test
    void editorCommitHistoryReturnsManualEntriesOnly() throws Exception {
        // editorCommitHistory 过滤 manual 类型
        service.saveEdits(runId, actor, false, aiCommit,
                List.of(Map.of("path", "source/a.c", "content", "editor v1")));
        var manualHistory = service.editorCommitHistory(runId, actor, false);
        assertThat(manualHistory).allMatch(h -> "manual".equals(h.type()));
    }


    @Test
    void editorWorkspaceReportsEmptyAiCommitWhenNoAgentFinishExists() throws Exception {
        // editorWorkspace 分支：仓库无 agent-finish 提交（只有 first-init）→ aiCommit 为空串、since=firstInit
        // 构造新仓库：init 后直接保存（无 agent 提交）
        var freshRun = UUID.randomUUID();
        Path freshRepo = Files.createDirectories(tempDir.resolve("runs").resolve(freshRun.toString()));
        var freshRepoService = new MigrationRepoService(new MigrationRepoService.ProcessGitCli());
        freshRepoService.initialize(freshRepo);
        Files.createDirectories(freshRepo.resolve("source"));
        Files.writeString(freshRepo.resolve("source/a.c"), "base\n");
        freshRepoService.commit(freshRepo, "manual", "init", "rvport-init", "first-init", false);
        // saveEdits 需要该 run 存在
        var freshRunView = new AiMigrationRunView(freshRun, project, null, null, null, "SUCCEEDED",
                Map.of(), 0, 0, 0, 0, null, null, null, null, null);
        when(repository.findRun(freshRun)).thenReturn(Optional.of(freshRunView));
        String savedBase = freshRepoService.headHashOrThrow(freshRepo);

        var ws = service.editorWorkspace(freshRun, actor, false);

        // 无 AI 提交 → aiCommit 空串、files 相对 firstInit 计算
        assertThat(ws.get("aiCommit")).isEqualTo("");
        assertThat((List<?>) ws.get("files")).isEmpty();
        assertThat(String.valueOf(ws.get("head"))).isNotBlank();
    }
}
