package cn.rvport.backend.source.baseline;

import static org.assertj.core.api.Assertions.*;
import cn.rvport.backend.source.*;
import cn.rvport.backend.source.submodule.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExpandedSourceImportTests {
    @TempDir Path root;
    final ManagedGitProcess process=new ManagedGitProcess();
    final ManagedSourceGit git=new ManagedSourceGit(process);
    final SubmoduleTree trees=new SubmoduleTree(process,git);
    final UUID project=UUID.randomUUID(),actor=UUID.randomUUID();
    GitOrigin origin(String upstream,String commit,String tree) {
        return new GitOrigin(UUID.randomUUID(),"flatten-v1","https://example.org/root","dev",upstream,commit,tree,null,List.of());
    }
    SourceRevisionView revision(String commit,GitOrigin origin) {
        return new SourceRevisionView(UUID.randomUUID(),project,SourceRevisionType.GIT,"v1","https://example.org/root",
                "https://example.org/root","dev",commit,null,"fixed",null,true,actor,OffsetDateTime.now(),origin);
    }
    String parent(Path repo,String commit) {return new String(process.run(repo,null,4096,"rev-parse",commit+"^"),StandardCharsets.UTF_8).trim();}

    @Test void dualLineageDedupeEmptyModuleUpdateAndSameTreeNewOrigin()throws Exception {
        Path remote=root.resolve("remote.git"),local=root.resolve("local.git"),files=Files.createDirectory(root.resolve("files"));
        git.initialize(remote);git.initialize(local);Files.writeString(files.resolve("dependency.h"),"before\n");
        var o1=git.prepare(remote,files,null,"upstream1");
        String b1=trees.commit(remote,o1.tree(),o1.commit(),"first-import");
        var fact=origin(o1.commit(),b1,o1.tree());var old=revision(b1,fact);
        git.importCommit(local,remote,b1,null);
        var replay=git.importExpanded(local,remote,b1,b1,origin(o1.commit(),b1,o1.tree()),old,true);
        assertThat(replay.changed()).isFalse();assertThat(replay.commit()).isEqualTo(b1);
        // 来源 O2 前进但树相同，仍生成 B2，父提交必须是平台 B1。
        String o2=trees.commit(remote,o1.tree(),o1.commit(),"upstream2");
        String candidate=trees.commit(remote,o1.tree(),o2,"second-import");
        var incoming=origin(o2,candidate,o1.tree());
        var second=git.importExpanded(local,remote,candidate,b1,incoming,old,true);
        assertThat(second.changed()).isTrue();assertThat(parent(local,second.commit())).isEqualTo(b1);
        assertThat(second.tree()).isEqualTo(o1.tree());
        assertThat(git.importExpanded(local,remote,candidate,b1,incoming,old,true)).isEqualTo(second);
        // 普通仓库首次转为托管展开，祖先检查使用原始 O1。
        assertThat(git.importExpanded(local,remote,candidate,o1.commit(),incoming,revision(o1.commit(),null),true).changed()).isTrue();
        var fixed=root.resolve("fixed");git.materialize(local,second.commit(),fixed);
        assertThat(Files.readString(fixed.resolve("dependency.h"))).isEqualTo("before\n");
        assertThat(incoming.submodules()).isEmpty();
    }

    @Test void localRepairAndRevertCannotBeOverwrittenEvenWithIdenticalTrees()throws Exception {
        Path remote=root.resolve("remote.git"),local=root.resolve("local.git"),files=Files.createDirectory(root.resolve("files"));
        git.initialize(remote);git.initialize(local);Files.writeString(files.resolve("a"),"same");
        var upstream=git.prepare(remote,files,null,"upstream");String base=trees.commit(remote,upstream.tree(),upstream.commit(),"base");
        git.importCommit(local,remote,base,null);var fact=origin(upstream.commit(),base,upstream.tree());var previous=revision(base,fact);
        assertThatThrownBy(()->git.importExpanded(local,remote,base,base,fact,previous,false)).extracting("code").isEqualTo("SOURCE_IMPORT_DIVERGED");
        String repair=trees.commit(local,upstream.tree(),base,"manual-or-revert");
        assertThatThrownBy(()->git.importExpanded(local,remote,base,repair,fact,revision(repair,fact),true)).extracting("code").isEqualTo("SOURCE_IMPORT_DIVERGED");
        var other=new GitOrigin(UUID.randomUUID(),"flatten-v1","https://other.org/root",null,upstream.commit(),base,upstream.tree(),null,List.of());
        assertThatThrownBy(()->git.importExpanded(local,remote,base,base,other,previous,true)).extracting("code").isEqualTo("SOURCE_IMPORT_DIVERGED");
        Files.writeString(files.resolve("a"),"fork");var fork=git.prepare(remote,files,null,"fork");
        assertThatThrownBy(()->git.importExpanded(local,remote,fork.commit(),base,origin(fork.commit(),fork.commit(),fork.tree()),previous,true))
                .extracting("code").isEqualTo("SOURCE_IMPORT_DIVERGED");
        var wrongTree=origin(upstream.commit(),base,"a".repeat(40));
        assertThatThrownBy(()->git.importExpanded(local,remote,base,base,wrongTree,previous,true)).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
        var corruptOld=revision(base,wrongTree);
        assertThatThrownBy(()->git.importExpanded(local,remote,base,base,fact,corruptOld,true)).extracting("code").isEqualTo("SOURCE_INPUT_SUPERSEDED");
    }
}
