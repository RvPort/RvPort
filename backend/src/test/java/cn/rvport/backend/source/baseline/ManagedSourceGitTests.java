package cn.rvport.backend.source.baseline;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.common.error.ApiException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedSourceGitTests {
    @Test void runSnapshotsIgnoreFiltersAndProtectHistoryButOnlyPublishSourceSubtree() throws Exception {
        Path workspace=Files.createDirectory(root.resolve("run"));
        process.run(null,null,4096,"init","--template=",workspace.toString());
        Path repo=workspace.resolve(".git");
        for(String part:List.of("baseline","input","source","output"))Files.createDirectory(workspace.resolve(part));
        Files.writeString(workspace.resolve("source/a.c"),"unchanged\r\nbytes\r\n");
        Files.writeString(workspace.resolve("source/.gitattributes"),"*.c filter=bad text eol=lf\n");
        process.run(repo,null,4096,"config","filter.bad.clean","sh -c 'exit 77'");
        Files.writeString(workspace.resolve("input/entries.json"),"{}");Files.writeString(workspace.resolve("output/result.json"),"excluded");
        Files.writeString(workspace.resolve(".prompt.txt"),"excluded");
        String a=git.snapshotRun(workspace,null,"initial",true);
        assertThat(git.entries(repo,a)).extracting(ManagedSourceGit.Entry::path).contains("source/a.c","input/entries.json").doesNotContain("output/result.json",".prompt.txt");
        assertThat(git.snapshotRun(workspace,a,"same",false)).isEqualTo(a);
        String marker=git.snapshotRun(workspace,a,"marker",true);assertThat(marker).isNotEqualTo(a);
        String sourceTree=git.runSourceTree(repo,marker);Path target=root.resolve("source-copy");git.materialize(repo,sourceTree,target);
        assertThat(Files.readAllBytes(target.resolve("a.c"))).isEqualTo(Files.readAllBytes(workspace.resolve("source/a.c")));
        process.run(repo,null,4096,"update-ref","HEAD",a);process.run(repo,null,4096,"reflog","expire","--expire=now","--all");
        process.run(repo,null,4096,"gc","--prune=now");assertThat(git.runSourceTree(repo,marker)).isEqualTo(sourceTree);
        assertThatThrownBy(()->git.runSourceTree(repo,"HEAD:source")).isInstanceOf(ApiException.class);
    }
    @TempDir Path root;
    final ManagedGitProcess process=new ManagedGitProcess();
    final ManagedSourceGit git=new ManagedSourceGit(process);

    @Test void snapshotsKeepExactBlobsDespiteAttributesAndUntrustedHooks() throws Exception {
        Path repo=root.resolve("managed.git"), source=Files.createDirectory(root.resolve("source"));git.initialize(repo);
        Files.createDirectories(source.resolve("src"));
        Files.write(source.resolve("src/a.c"),"line\r\n$Format:%H$\n".getBytes(StandardCharsets.UTF_8));
        Files.writeString(source.resolve(".gitattributes"),"src/a.c export-ignore filter=evil\n*.c export-subst\n");
        Files.createDirectories(repo.resolve("hooks"));
        Files.writeString(repo.resolve("hooks/pre-commit"),"#!/bin/sh\nexit 99\n");
        Files.setPosixFilePermissions(repo.resolve("hooks/pre-commit"),java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        var a=git.prepare(repo,source,null,"initial");
        assertThat(a.changed()).isTrue(); assertThat(git.tree(repo,a.commit())).isEqualTo(a.tree());
        var entries=git.entries(repo,a.commit());assertThat(entries).extracting(ManagedSourceGit.Entry::path).containsExactly(".gitattributes","src/a.c");
        Path snapshot=root.resolve("snapshot");git.materialize(repo,a.commit(),snapshot);
        assertThat(Files.readAllBytes(snapshot.resolve("src/a.c"))).isEqualTo(Files.readAllBytes(source.resolve("src/a.c")));
        assertThat(git.prepare(repo,source,a.commit(),"same")).isEqualTo(new ManagedSourceGit.Prepared(a.commit(),a.tree(),false));
        Files.writeString(source.resolve("src/a.c"),"repair\n");
        var b=git.prepare(repo,source,a.commit(),"repair");
        assertThat(b.changed()).isTrue();assertThat(b.commit()).isNotEqualTo(a.commit());
        assertThat(new String(process.run(repo,null,4096,"rev-parse",b.commit()+"^"),StandardCharsets.UTF_8).trim()).isEqualTo(a.commit());
        git.alignHead(repo,b.commit());
        assertThat(new String(process.run(repo,null,4096,"rev-parse","refs/heads/managed"),StandardCharsets.UTF_8).trim()).isEqualTo(b.commit());
        assertThat(Files.readString(snapshot.resolve("src/a.c"))).startsWith("line\r\n");
        assertThatThrownBy(()->git.initialize(repo)).hasMessage("SOURCE_REPOSITORY_ALREADY_EXISTS");
        assertThatThrownBy(()->git.materialize(repo,b.commit(),snapshot)).isInstanceOf(FileAlreadyExistsException.class);
    }

    @Test void gitImportsPreserveOriginalCommitAndRejectDivergentHistory() throws Exception {
        Path fetched=root.resolve("fetched.git"), managed=root.resolve("managed.git"), source=Files.createDirectory(root.resolve("source"));
        git.initialize(fetched);git.initialize(managed);Files.writeString(source.resolve("a"),"one");
        var a=git.prepare(fetched,source,null,"initial");
        assertThat(git.importCommit(managed,fetched,a.commit(),null)).isEqualTo(a);
        assertThat(git.importCommit(managed,fetched,a.commit(),a.commit()).changed()).isFalse();
        Files.writeString(source.resolve("a"),"two");var b=git.prepare(fetched,source,a.commit(),"remote");
        assertThat(git.importCommit(managed,fetched,b.commit(),a.commit()).commit()).isEqualTo(b.commit());
        Files.writeString(source.resolve("a"),"local");var c=git.prepare(managed,source,a.commit(),"local");
        assertThatThrownBy(()->git.importCommit(managed,fetched,b.commit(),c.commit())).isInstanceOfSatisfying(ApiException.class,
                ex->assertThat(ex.code()).isEqualTo("SOURCE_IMPORT_DIVERGED"));
    }

    @Test void rejectsMetadataLinksLfsAndUnsafePathsBeforePublication() throws Exception {
        Path repo=root.resolve("managed.git"), source=Files.createDirectory(root.resolve("source"));git.initialize(repo);
        Files.createDirectory(source.resolve(".git"));
        assertThatThrownBy(()->git.prepare(repo,source,null,"first")).isInstanceOf(ApiException.class);
        Files.delete(source.resolve(".git"));
        Path outside=Files.writeString(root.resolve("secret"),"private");Files.createSymbolicLink(source.resolve("link"),outside);
        assertThatThrownBy(()->git.prepare(repo,source,null,"first")).isInstanceOf(ApiException.class);
        Files.delete(source.resolve("link"));Files.writeString(source.resolve("lfs"),"version https://git-lfs.github.com/spec/v1\noid sha256:xxx\n");
        assertThatThrownBy(()->git.prepare(repo,source,null,"first")).isInstanceOf(ApiException.class);
        for(String path:new String[]{null,"","/a","a\\b","C:a","a/../b","a/./b",".GIT/x","a//b","a/","a\0b"})
            assertThatThrownBy(()->ManagedSourceGit.requirePath(path)).isInstanceOf(ApiException.class);
        ManagedSourceGit.requirePath("src/a 文件.c");
        for(String message:new String[]{null," ","x".repeat(4097)})
            assertThatThrownBy(()->git.prepare(repo,source,null,message)).isInstanceOf(ApiException.class);
    }

    @Test void fileModesAndEmptyTreeRoundTrip() throws Exception {
        Path repo=root.resolve("repo.git"), source=Files.createDirectory(root.resolve("source"));git.initialize(repo);
        var empty=git.prepare(repo,source,null,"empty");assertThat(git.entries(repo,empty.commit())).isEmpty();
        Path script=Files.writeString(source.resolve("script"),"#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(script,java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        var executable=git.prepare(repo,source,empty.commit(),"executable");git.materialize(repo,executable.commit(),root.resolve("copy"));
        assertThat(Files.isExecutable(root.resolve("copy/script"))).isTrue();
    }

    @Test void malformedTreeAndUnsupportedModesFailClosed() {
        var mock=mock(ManagedGitProcess.class);var adapter=new ManagedSourceGit(mock);Path repo=root.resolve("repo");
        for(String tree:List.of("invalid\0","100644 blob\ta\0","160000 commit "+"a".repeat(40)+"\tx\0",
                "100600 blob "+"a".repeat(40)+"\tx\0",
                ("100644 blob "+"a".repeat(40)+"\tx\0").repeat(2),
                "100644 blob "+"a".repeat(40)+"\tx\0"+"100644 blob "+"a".repeat(40)+"\tx/y\0")) {
            when(mock.run(eq(repo),isNull(),eq(16*1024*1024),eq("ls-tree"),eq("-r"),eq("-z"),anyString()))
                    .thenReturn(tree.getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(()->adapter.entries(repo,"a".repeat(40))).isInstanceOf(ApiException.class);
        }
        when(mock.run(eq(repo),isNull(),eq(4096),eq("cat-file"),eq("-s"),anyString()))
                .thenReturn(Long.toString(ManagedSourceGit.MAX_FILE_BYTES+1L).getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(()->adapter.blob(repo,"a".repeat(40))).isInstanceOf(ApiException.class);
    }

    @Test void applyPatchEditsMatchingDirectoryAndMapsCheckFailureToWorkspaceChanged() throws Exception {
        Path work=Files.createDirectory(root.resolve("work"));
        Files.createDirectories(work.resolve("source"));
        Files.writeString(work.resolve("source/a.c"),"original\n");
        String patch="diff --git a/source/a.c b/source/a.c\nindex 1111111..2222222 100644\n"
                +"--- a/source/a.c\n+++ b/source/a.c\n@@ -1 +1 @@\n-original\n+fixed\n";
        // checkOnly 预检不落内容；实际 apply 修改文件
        git.applyPatch(work,patch.getBytes(StandardCharsets.UTF_8),true);
        assertThat(Files.readString(work.resolve("source/a.c"))).isEqualTo("original\n");
        git.applyPatch(work,patch.getBytes(StandardCharsets.UTF_8),false);
        assertThat(Files.readString(work.resolve("source/a.c"))).isEqualTo("fixed\n");
        // 补丁与内容冲突（基线行不匹配）→ SOURCE_WORKSPACE_CHANGED 409（快进守卫用户语义）
        Path diverged=Files.createDirectory(root.resolve("diverged"));
        Files.createDirectories(diverged.resolve("source"));
        Files.writeString(diverged.resolve("source/a.c"),"manually edited\n");
        assertThatThrownBy(()->git.applyPatch(diverged,patch.getBytes(StandardCharsets.UTF_8),true))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("SOURCE_WORKSPACE_CHANGED");
        assertThat(Files.readString(diverged.resolve("source/a.c"))).isEqualTo("manually edited\n");
        // 预检失败同样映射，且不改动目录
        assertThatThrownBy(()->git.applyPatch(diverged,patch.getBytes(StandardCharsets.UTF_8),false))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("SOURCE_WORKSPACE_CHANGED");
    }

    @Test void applyPatchRejectsPathEscapesOutsideTargetDirectory() throws Exception {
        Path work=Files.createDirectory(root.resolve("work"));
        Files.createDirectories(work.resolve("source"));
        Files.writeString(work.resolve("source/a.c"),"original\n");
        Files.writeString(root.resolve("outside"),"secret\n");
        String escape="diff --git a/../outside b/../outside\nindex 1111111..2222222 100644\n"
                +"--- a/../outside\n+++ b/../outside\n@@ -1 +1 @@\n-secret\n+pwned\n";
        assertThatThrownBy(()->git.applyPatch(work,escape.getBytes(StandardCharsets.UTF_8),false))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("SOURCE_WORKSPACE_CHANGED");
        assertThat(Files.readString(root.resolve("outside"))).isEqualTo("secret\n");
    }

    @Test void patchAppliedDistinguishesAlreadyPatchedFromOriginalOrDiverged() throws Exception {
        String patch="diff --git a/source/a.c b/source/a.c\nindex 1111111..2222222 100644\n"
                +"--- a/source/a.c\n+++ b/source/a.c\n@@ -1 +1 @@\n-original\n+fixed\n";
        Path fresh=Files.createDirectory(root.resolve("fresh"));
        Files.createDirectories(fresh.resolve("source"));Files.writeString(fresh.resolve("source/a.c"),"original\n");
        assertThat(git.patchApplied(fresh,patch.getBytes(StandardCharsets.UTF_8))).isFalse();
        Path patched=Files.createDirectory(root.resolve("patched"));
        Files.createDirectories(patched.resolve("source"));Files.writeString(patched.resolve("source/a.c"),"fixed\n");
        assertThat(git.patchApplied(patched,patch.getBytes(StandardCharsets.UTF_8))).isTrue();
        // 人工分叉内容：正反向都套不上 → false（区分不出"未应用"，调用方以正向 apply 为准）
        Path diverged=Files.createDirectory(root.resolve("diverged"));
        Files.createDirectories(diverged.resolve("source"));Files.writeString(diverged.resolve("source/a.c"),"edited\n");
        assertThat(git.patchApplied(diverged,patch.getBytes(StandardCharsets.UTF_8))).isFalse();
    }
}
