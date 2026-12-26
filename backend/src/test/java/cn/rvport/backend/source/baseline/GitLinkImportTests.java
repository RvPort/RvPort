package cn.rvport.backend.source.baseline;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitLinkImportTests {
    @TempDir Path temp;
    final ManagedGitProcess commands = new ManagedGitProcess();
    final ManagedSourceGit git = new ManagedSourceGit(commands);

    @Test void importsAndRebuildsFixedGitLinksWithoutChangingIdentity() throws Exception {
        Path source = temp.resolve("original");
        String commit = System.getenv("RVPORT_TEST_HNSWLIB_SHA");
        if (commit == null) {
            Files.createDirectories(source.resolve("python_bindings"));
            Files.writeString(source.resolve("setup.py"), "original\n");
            Files.createSymbolicLink(source.resolve("python_bindings/setup.py"), Path.of("../setup.py"));
            commands.run(null,null,4096,"init","--template=",source.toString());
            commands.run(null,null,4096,"-C",source.toString(),"add","-A");
            commands.run(null,null,4096,"-C",source.toString(),"commit","-qm","test");
            source = source.resolve(".git");
            commit = new String(commands.run(source,null,4096,"rev-parse","HEAD")).trim();
        } else {
            source = Path.of("/data/hns.git");
        }
        Path repo = temp.resolve("managed.git");
        git.initialize(repo);
        var imported = git.importCommit(repo,source,commit,null);
        assertThat(imported.commit()).isEqualTo(commit);
        assertThat(imported.tree()).isEqualTo(git.tree(source,commit));
        Path snapshot = temp.resolve("fixed");
        git.materialize(repo,commit,snapshot);
        Path link = snapshot.resolve("python_bindings/setup.py");
        assertThat(Files.readSymbolicLink(link)).isEqualTo(Path.of("../setup.py"));
        assertThat(Files.isSameFile(link,snapshot.resolve("setup.py"))).isTrue();
        assertThat(git.prepare(repo,snapshot,commit,"roundtrip").changed()).isFalse();
        Files.writeString(snapshot.resolve("setup.py"),"edited");
        var next = git.prepare(repo,snapshot,commit,"repair");
        assertThat(new String(commands.run(repo,null,4096,"diff","--name-only",commit,next.commit())).trim()).isEqualTo("setup.py");
        Path fixed = temp.resolve("repaired");
        git.materialize(repo,next.commit(),fixed);
        assertThat(Files.readString(fixed.resolve("python_bindings/setup.py"))).isEqualTo("edited");
        System.out.println("Git link verified: "+commit+" tree "+imported.tree()+" repair "+next.commit());
    }
}
