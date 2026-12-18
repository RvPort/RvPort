package cn.rvport.backend.ai.migration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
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

    @Test
    void showFileRejectsNullRef() {
        assertThatThrownBy(() -> repo.showFile(repoPath, null, "source/a.c"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void changedFilesReturnsEmptyWhenNoChanges() throws Exception {
        var files = repo.changedFiles(repoPath, repo.headHashOrThrow(repoPath));
        assertThat(files).isEmpty();
    }

    @Test
    void commitPatchRejectsUnsafeRef() {
        assertThatThrownBy(() -> repo.commitPatch(repoPath, "malicious;rm"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aiCommitHashReturnsNullWhenNoAgentCommits() throws Exception {
        assertThat(repo.aiCommitHash(repoPath)).isNull();
    }

    @Test
    void requireSafePathRejectsNullBlankAndTraversalVariants() {
        // requireSafePath 全半边：blank 与 null（133 行未覆盖分支）；已覆盖的 ..、绝对路径形态作为回归保留
        assertThatThrownBy(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(repo, "requireSafePath", "  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(repo, "requireSafePath", (String) null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(repo, "requireSafePath", "a\\b.c"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void commitSkipsEmptyWorktreeWithoutForce() throws Exception {
        // 非 force + 无改动 → 跳过提交（212 行 status blank 半边），HEAD 不变
        var before = repo.headHashOrThrow(repoPath);
        var commit = repo.commit(repoPath, "manual", "end", "rvport-agent", "editor-save", false);
        assertThat(commit).isEqualTo(before);
    }

    @Test
    void commitLabelValidationRejectsUnknownStageSrcAndReason() {
        // validate 白名单半边：stage/src 不在白名单、migration-rollback 的 marker 约束（192 行半边）
        var badStage = org.springframework.test.util.ReflectionTestUtils.invokeMethod(repo, "validate", "ai", "bogus-stage", "rvport-agent", "agent-finish");
        var badSrc = org.springframework.test.util.ReflectionTestUtils.invokeMethod(repo, "validate", "ai", "end", "bogus-src", "agent-finish");
        var rollbackWrongType = org.springframework.test.util.ReflectionTestUtils.invokeMethod(repo, "validate", "ai", "marker", "rvport-boundary", "migration-rollback");
        var rollbackOk = org.springframework.test.util.ReflectionTestUtils.invokeMethod(repo, "validate", "marker", "marker", "rvport-boundary", "migration-rollback");
        assertThat((String) badStage).contains("stage");
        assertThat((String) badSrc).contains("src");
        assertThat((String) rollbackWrongType).contains("migration-rollback");
        assertThat((String) rollbackOk).isNull();
    }

    @Test
    void reasonDisplayCoversEveryWhitelistedReason() {
        // reasonDisplay switch 全臂（441 行部分半边）
        for (String reason : new String[]{"first-init", "agent-start", "agent-finish", "intermediate-user-stop",
                "intermediate-error", "stage-end-success", "stage-end-error", "stage-end-cancel", "migration-rollback"}) {
            var display = org.springframework.test.util.ReflectionTestUtils.invokeMethod(repo, "reasonDisplay", reason);
            assertThat((String) display).isNotBlank();
        }
    }


    @Test
    void hasCommitWithSourceTreeMatchesAndMissesCorrectly() throws Exception {
        // 编辑器发布快进判据：命中（提交 source 子树 == 给定树）/未命中（树不存在于任何提交）
        String head = repo.headHashOrThrow(repoPath);
        String headTree = repo.gitRead(repoPath, "rev-parse", head + ":source").trim();
        assertThat(repo.hasCommitWithSourceTree(repoPath, headTree)).isTrue();
        assertThat(repo.hasCommitWithSourceTree(repoPath, "f".repeat(40))).isFalse();
    }

    @Test
    void hasCommitWithSourceTreeSkipsCommitsWithoutSourceDir() throws Exception {
        // 提交无 source 路径（根级文件提交）→ continue 跳过，不误报
        Files.writeString(repoPath.resolve("root-only.txt"), "no source dir");
        gitRaw(repoPath, "add", "-A");
        gitRaw(repoPath, "commit", "-q", "-m", "root only");
        String rootTree = repo.gitRead(repoPath, "rev-parse", "HEAD^{tree}").trim();
        // 树 SHA 是根树不是 source 子树——查不到任何 source 子树等于它的提交 → false 且不抛
        assertThat(repo.hasCommitWithSourceTree(repoPath, rootTree)).isFalse();
    }

    @Test
    void hasCommitWithSourceTreeFalseWhenLogEmpty() throws Exception {
        // unborn 仓库（无提交）：log 输出空 → false
        Path fresh = tempDir.resolve("fresh");
        repo.initialize(fresh);
        assertThat(repo.hasCommitWithSourceTree(fresh, "f".repeat(40))).isFalse();
    }

    /** 裸 git 命令（临时提交身份）。 */
    private void gitRaw(Path repo, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@t"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(repo.toFile())
                .redirectErrorStream(true).start();
        if (process.waitFor() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed");
        }
    }
}