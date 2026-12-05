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
        service = new AiMigrationHistoryService(repository, repo, access, statusWriter);
        // workspaceRoot 注入到 tempDir（repoPathOf 用它定位 runs/{runId}）
        service.initWorkspaceRootForTest(new cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties(
                "container", "rvport-ai-executor:local", "rvport-ai-skills", java.time.Duration.ofHours(2),
                1, "https://github.com/zte-riscv/rvport-skills.git", "master",
                "/var/lib/rvport/ai-skills", "", tempDir.toString(), tempDir.toString()));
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
        // 文件内容已写入
        assertThat(Files.readString(repoPath.resolve("source").resolve("a.c")))
                .contains("manually edited a");
        // 提交历史含 manual 编辑提交
        var history = service.history(runId, actor, false);
        assertThat(history).anyMatch(h -> "manual".equals(h.type()) && h.current());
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
        var patch = service.editorPatch(runId, actor, false, save.get("commit"));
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
}
