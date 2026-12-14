package cn.rvport.backend.source.submodule;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.source.baseline.*;
import cn.rvport.backend.source.runtime.*;
import cn.rvport.backend.worker.TaskExecutionContext;
import java.nio.file.*;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** 外部固定样本验收独立启用，不把可用性当作默认单测成功条件。 */
@EnabledIfEnvironmentVariable(named="RVPORT_SUBMODULE_PUBLIC_TEST",matches="true")
class SubmodulePublicSourceTests {
    @TempDir Path root;
    @Test void vectorscanPinnedSimdeIsMaterializedWithoutSubmoduleMetadata()throws Exception {
        String upstream="f87063ca94adccce8c1408e6426fb4407b3208c4";
        var context=mock(TaskExecutionContext.class);var process=new ManagedGitProcess();var git=new ManagedSourceGit(process);
        var trees=new SubmoduleTree(process,git);var client=new ProcessGitClientAdapter();
        var resolver=new GitSubmoduleResolver(client,trees,git,8,128,2147483648L);
        Path fetched=root.resolve("vectorscan");Instant deadline=Instant.now().plusSeconds(300);
        try(var budget=resolver.budget(fetched,deadline,context)) {
            var command=new GitSyncCommand("https://github.com/VectorCamp/vectorscan",null,upstream,fetched,null,Duration.ofSeconds(300),budget::register,true);
            var result=client.sync(command);assertThat(result.exitCode()).withFailMessage(result.stderr()).isZero();assertThat(result.actualCommit()).isEqualTo(upstream);
            var expanded=resolver.resolve(command,upstream,UUID.randomUUID(),false,deadline,context);
            assertThat(expanded.origin().submodules()).anySatisfy(module->assertThat(module.commit()).isEqualTo("416091ebdb9e901b29d026633e73167d6353a0b0"));
            Path fixed=root.resolve("fixed");git.materialize(fetched.resolve(".git"),expanded.commit(),fixed);
            assertThat(trees.links(fetched.resolve(".git"),expanded.commit())).isEmpty();
            try(var paths=Files.walk(fixed)){assertThat(paths.noneMatch(p->p.getFileName().toString().equalsIgnoreCase(".git"))).isTrue();}
            Path evidence=Path.of("target/submodule-public-origin.json");Files.writeString(evidence,GitOriginRepository.encode(expanded.origin()));
            assertThat(git.entries(fetched.resolve(".git"),expanded.commit())).hasSizeGreaterThan(1000);
            System.out.println("SUBMODULE_PUBLIC_SUCCESS upstream="+upstream+" managed="+expanded.commit()+" tree="+expanded.origin().expandedTree());
        }
    }
}
