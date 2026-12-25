package cn.rvport.backend.source.submodule;

import static org.assertj.core.api.Assertions.*;
import cn.rvport.backend.source.baseline.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SubmoduleTreeTests {
    @TempDir Path root;
    final ManagedGitProcess process=new ManagedGitProcess();
    final ManagedSourceGit git=new ManagedSourceGit(process);
    final SubmoduleTree trees=new SubmoduleTree(process,git);

    String blob(Path repo,String value){return text(process.run(repo,value.getBytes(StandardCharsets.UTF_8),4096,"hash-object","-w","--stdin"));}
    String tree(Path repo,String value){return text(process.run(repo,value.getBytes(StandardCharsets.UTF_8),4096,"mktree","--missing","-z"));}
    String commit(Path repo,String tree){return text(process.run(repo,"fixture\n".getBytes(StandardCharsets.UTF_8),4096,"commit-tree",tree));}
    static String text(byte[] input){return new String(input,StandardCharsets.UTF_8).trim();}
    @Test void expandsPinnedObjectsAndPreservesBytesModesCommentsAndParent() throws Exception {
        Path repo=root.resolve("source.git");git.initialize(repo);
        String content=blob(repo,"line\r\n$Format:%H$\n");
        String dependencyTree=tree(repo,"100755 blob "+content+"\texecutable\0");
        String dependency=commit(repo,dependencyTree);
        String config=blob(repo,"# keep this comment\n[other]\n enabled = true\n[submodule \"a\"]\n path = vendor\n url = ../lib.git\n branch = moving\n update = !exit 99\n");
        String rootTree=tree(repo,"100644 blob "+config+"\t.gitmodules\0"+"160000 commit "+dependency+"\tvendor\0");
        String upstream=commit(repo,rootTree);
        assertThat(trees.links(repo,upstream)).containsExactly(new SubmoduleTree.Link("vendor",dependency,"../lib.git"));
        String expanded=trees.flatten(repo,upstream,Map.of("vendor",dependencyTree));
        String managed=trees.commit(repo,expanded,upstream,"same-import");
        assertThat(trees.commit(repo,expanded,upstream,"same-import")).isEqualTo(managed);
        assertThat(text(process.run(repo,null,4096,"rev-parse",managed+"^"))).isEqualTo(upstream);
        assertThat(git.entries(repo,managed)).extracting(ManagedSourceGit.Entry::path).containsExactly(".gitmodules","vendor/executable");
        Path files=root.resolve("materialized");git.materialize(repo,managed,files);
        assertThat(Files.readAllBytes(files.resolve("vendor/executable"))).isEqualTo("line\r\n$Format:%H$\n".getBytes(StandardCharsets.UTF_8));
        assertThat(Files.isExecutable(files.resolve("vendor/executable"))).isTrue();
        assertThat(Files.readString(files.resolve(".gitmodules"))).contains("keep this comment","[other]").doesNotContain("submodule","moving","exit 99");
        assertThatThrownBy(()->trees.flatten(repo,upstream,Map.of())).isInstanceOf(SubmoduleFailure.class);
        assertThatThrownBy(()->trees.flatten(repo,upstream,Map.of("vendor",dependencyTree,"extra",dependencyTree))).isInstanceOf(SubmoduleFailure.class);
    }
    @Test void rejectsMissingOrAmbiguousConfigAndPreservesOrdinaryTrees() throws Exception {
        Path repo=root.resolve("repo.git");git.initialize(repo);
        String normal=tree(repo,"100644 blob "+blob(repo,"hello")+"\ta.c\0"), normalCommit=commit(repo,normal);
        assertThat(trees.links(repo,normalCommit)).isEmpty();
        assertThat(trees.flatten(repo,normalCommit,Map.of())).isEqualTo(normal);
        String link="160000 commit "+normalCommit+"\tlib\0";
        assertThatThrownBy(()->trees.links(repo,commit(repo,tree(repo,link)))).isInstanceOf(SubmoduleFailure.class);
        for(String invalid:List.of("[submodule \"x\"]\npath=lib\n", "[submodule \"x\"]\npath=other\nurl=https://x.org/a\n",
                "[submodule \"x\"]\npath=lib\nurl=\n", "[submodule \"x\"]\npath=lib\nurl\n",
                "[submodule \"x\"]\npath=lib\nurl=https://x.org/a\n[submodule \"y\"]\npath=lib\nurl=https://x.org/b\n",
                "[submodule \"x\"]\npath=lib\npath=lib\nurl=https://x.org/a\n", "not [ valid")) {
            String config=blob(repo,invalid), bad=commit(repo,tree(repo,"100644 blob "+config+"\t.gitmodules\0"+link));
            assertThatThrownBy(()->trees.links(repo,bad)).isInstanceOf(SubmoduleFailure.class);
        }
        String executableConfig=commit(repo,tree(repo,"100755 blob "+blob(repo,"[submodule \"x\"]\npath=lib\nurl=https://x.org/a\n")+"\t.gitmodules\0"+link));
        assertThatThrownBy(()->trees.links(repo,executableConfig)).isInstanceOf(SubmoduleFailure.class);
        String directoryTree=tree(repo,"040000 tree "+normal+"\t源 码\0");
        assertThat(trees.flatten(repo,commit(repo,directoryTree),Map.of())).isEqualTo(directoryTree);
        String empty=tree(repo,"");assertThat(trees.flatten(repo,commit(repo,empty),Map.of())).isEqualTo(empty);
    }

    @Test void rejectsCorruptObjectOutputAndNonFileMetadata() {
        var mocked=org.mockito.Mockito.mock(ManagedGitProcess.class);var managed=org.mockito.Mockito.mock(ManagedSourceGit.class);
        String sha="a".repeat(40);Path repo=root.resolve("mock.git");
        for(String output:List.of("invalid\0","100644\tx\0","040000 tree "+sha+"\t.gitmodules\0")) {
            org.mockito.Mockito.when(mocked.run(repo,null,16*1024*1024,"ls-tree","-r","-z",sha))
                    .thenReturn(output.getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(()->new SubmoduleTree(mocked,managed).links(repo,sha)).isInstanceOf(SubmoduleFailure.class);
        }
    }
    @Test void validatesLinksInFinalMountContextIncludingRepeatedMounts() throws Exception {
        Path repo=root.resolve("mount.git");git.initialize(repo);
        String inner=tree(repo,"120000 blob "+blob(repo,"../../root.c")+"\tfile\0");
        String child=tree(repo,"040000 tree "+inner+"\tnested\0");
        String sha=commit(repo,child);
        String upstream=commit(repo,tree(repo,"100644 blob "+blob(repo,"ok")+"\troot.c\0"
                +"160000 commit "+sha+"\tleft\0"+"160000 commit "+sha+"\tright\0"));
        String expanded=trees.flatten(repo,upstream,Map.of("left",child,"right",child));
        Path copy=root.resolve("files");
        git.materialize(repo,commit(repo,expanded),copy);
        for (String side:List.of("left","right")) {
            Path link=copy.resolve(side+"/nested/file");
            assertThat(Files.readSymbolicLink(link)).isEqualTo(Path.of("../../root.c"));
            assertThat(Files.readString(link)).isEqualTo("ok");
        }
        String unsafe=trees.flatten(repo,upstream,Map.of("left",inner,"right",child));
        assertThatThrownBy(()->git.entries(repo,commit(repo,unsafe)))
                .isInstanceOfSatisfying(cn.rvport.backend.common.error.ApiException.class,
                    e->assertThat(e.details()).containsEntry("relativePath","left/file"));
        for (String bad:List.of("s".repeat(5000),"./.git/HEAD")) {
            String badTree=tree(repo,"120000 blob "+blob(repo,bad)+"\talias\0");
            assertThatThrownBy(()->git.entries(repo,commit(repo,badTree)))
                    .isInstanceOfSatisfying(cn.rvport.backend.common.error.ApiException.class,
                        e->assertThat(e.details()).containsEntry("mode","120000"));
        }
    }

    @Test void unsupportedDependencyObjectsRetainTheirRelativeLocation()throws Exception {
        Path repo=root.resolve("unsupported.git");git.initialize(repo);
        String lfs=blob(repo,"version https://git-lfs.github.com/spec/v1\noid sha256:test\n");
        String lfsTree=tree(repo,"100644 blob "+lfs+"\tasset\0");
        String rootTree=tree(repo,"040000 tree "+lfsTree+"\tvendor\0");
        assertThatThrownBy(()->git.materialize(repo,commit(repo,rootTree),root.resolve("lfs-copy")))
                .isInstanceOfSatisfying(cn.rvport.backend.common.error.ApiException.class,e->assertThat(e.details()).containsEntry("relativePath","vendor/asset"));
        String linkTree=tree(repo,"120000 blob "+blob(repo,"../outside")+"\tlink\0");
        assertThatThrownBy(()->git.entries(repo,commit(repo,linkTree)))
                .isInstanceOfSatisfying(cn.rvport.backend.common.error.ApiException.class,e->assertThat(e.details()).containsEntry("relativePath","link"));
    }
}
