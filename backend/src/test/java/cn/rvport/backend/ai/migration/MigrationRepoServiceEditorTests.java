package cn.rvport.backend.ai.migration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 编辑修复结果（editor）git 能力单测：headHashOrThrow/aiCommitHash/showFile/changedFiles/commitPatch/requireSafePath。 */
class MigrationRepoServiceEditorTests {

    @TempDir
    Path tempDir;

    private final MigrationRepoService repo = new MigrationRepoService(new MigrationRepoService.ProcessGitCli());
    private Path repoPath;

    @BeforeEach
    void initRepo() throws Exception {
        repoPath = tempDir.resolve("repo");
        repo.initialize(repoPath);
        Files.createDirectories(repoPath.resolve("source"));
        Files.writeString(repoPath.resolve("source/a.c"), "original a");
        Files.writeString(repoPath.resolve("source/b.c"), "original b");
        repo.commit(repoPath, "manual", "init", "rvport-init", "first-init", false);
    }

    @Test
    void headHashOrThrowReturnsCurrentHead() throws Exception {
        assertThat(repo.headHashOrThrow(repoPath)).isEqualTo(repo.headHash(repoPath).orElseThrow());
    }

    @Test
    void aiCommitHashFindsAgentFinishCommit() throws Exception {
        Files.writeString(repoPath.resolve("source/a.c"), "migrated a");
        repo.commit(repoPath, "ai", "start", "rvport-agent", "agent-start", false);
        Files.writeString(repoPath.resolve("source/a.c"), "migrated a v2");
        repo.commit(repoPath, "ai", "end", "rvport-agent", "agent-finish", true);
        assertThat(repo.aiCommitHash(repoPath)).isNotNull();
    }

    @Test
    void showFileReadsFileAtRef() throws Exception {
        var head = repo.headHashOrThrow(repoPath);
        assertThat(repo.showFile(repoPath, head, "source/a.c")).contains("original a");
    }

    @Test
    void showFileRejectsUnsafeRefAndPath() {
        assertThatThrownBy(() -> repo.showFile(repoPath, "HEAD", "../escape"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.showFile(repoPath, "HEAD", "/abs/path"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.showFile(repoPath, "malicious;rm", "source/a.c"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void changedFilesListsDiffAgainstBaseline() throws Exception {
        Files.writeString(repoPath.resolve("source/a.c"), "migrated a");
        repo.commit(repoPath, "manual", "end", "rvport-agent", "editor-save", false);
        var files = repo.changedFiles(repoPath, firstBaseline(repoPath));
        assertThat(files).contains("source/a.c");
    }

    @Test
    void commitPatchReturnsCommitDiff() throws Exception {
        Files.createDirectories(repoPath.resolve("source"));
        Files.writeString(repoPath.resolve("source/a.c"), "patched");
        repo.commit(repoPath, "manual", "end", "rvport-agent", "editor-save", true);
        var head = repo.headHashOrThrow(repoPath);
        var patch = repo.commitPatch(repoPath, head);
        assertThat(patch).contains("a/source/a.c").contains("patched");
    }

    private String firstBaseline(Path repoPath) throws Exception {
        return repo.firstInitHash(repoPath);
    }
}
