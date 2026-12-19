package cn.rvport.backend.source.submodule;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.source.baseline.*;
import cn.rvport.backend.source.runtime.*;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.sun.net.httpserver.HttpServer;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.net.InetSocketAddress;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitSubmoduleResolverTests {
    @TempDir Path root;
    final ManagedGitProcess process=new ManagedGitProcess();
    final ManagedSourceGit git=new ManagedSourceGit(process);
    final SubmoduleTree trees=new SubmoduleTree(process,git);
    final TaskExecutionContext context=mock(TaskExecutionContext.class);
    String text(byte[] input){return new String(input,StandardCharsets.UTF_8).trim();}
    String blob(Path repo,String content){return text(process.run(repo,content.getBytes(StandardCharsets.UTF_8),4096,"hash-object","-w","--stdin"));}
    String tree(Path repo,String content){return text(process.run(repo,content.getBytes(StandardCharsets.UTF_8),4096,"mktree","--missing","-z"));}
    String commit(Path repo,String tree,String parent){
        String result=parent==null?text(process.run(repo,"fixture\n".getBytes(StandardCharsets.UTF_8),4096,"commit-tree",tree)):trees.commit(repo,tree,parent,"fixture");
        process.run(repo,null,4096,"update-ref","HEAD",result);process.run(repo,null,4096,"update-server-info");return result;
    }
    String plain(Path repo,String name,String content,String parent)throws Exception {
        if(!Files.exists(repo))git.initialize(repo);
        return commit(repo,tree(repo,"100644 blob "+blob(repo,content)+"\t"+name+"\0"),parent);
    }
    String module(Path repo,String url,String child,String parent)throws Exception {
        if(!Files.exists(repo))git.initialize(repo);
        String config="[submodule \"dependency\"]\npath=lib\nurl="+url+"\nbranch=master\n";
        return commit(repo,tree(repo,"100644 blob "+blob(repo,config)+"\t.gitmodules\0"
                +"100644 blob "+blob(repo,"main\r\n")+"\tmain.c\0"+"160000 commit "+child+"\tlib\0"),parent);
    }
    HttpServer serve()throws Exception {
        HttpServer server=HttpServer.create(new InetSocketAddress("0.0.0.0",0),0);
        server.createContext("/", exchange->{
            Path path=root.resolve(exchange.getRequestURI().getPath().substring(1)).normalize();
            if(!path.startsWith(root)||!Files.isRegularFile(path)){exchange.sendResponseHeaders(404,-1);exchange.close();return;}
            byte[] data=Files.readAllBytes(path);exchange.sendResponseHeaders(200,data.length);
            try(var output=exchange.getResponseBody()){output.write(data);}
        });server.start();return server;
    }
    GitSyncCommand command(String url,Path directory){return new GitSyncCommand(url,null,null,directory,null,Duration.ofSeconds(30),p->{},true);}

    @Test void realHttpFetchPinsNestedVersionsDespiteMovingDependencyBranchAndProducesOrdinaryFiles()throws Exception {
        var server=serve();
        try {
            String base="http://127.0.0.1:"+server.getAddress().getPort();
            Path leaf=root.resolve("leaf.git"),child=root.resolve("child.git"),main=root.resolve("main.git");
            String leafA=plain(leaf,"leaf.h","old leaf",null);
            plain(leaf,"leaf.h","new leaf",leafA);
            String childA=module(child,"../leaf.git",leafA,null);
            String mainA=module(main,"../child.git",childA,null);
            Path copy=root.resolve("copy");var command=command(base+"/main.git",copy);
            var client=new ProcessGitClientAdapter();
            assertThat(client.sync(command).actualCommit()).isEqualTo(mainA);
            var resolver=new GitSubmoduleResolver(client,trees,git,8,128,1024*1024*20);
            UUID importId=UUID.randomUUID();
            var result=resolver.resolve(command,mainA,importId,false,Instant.now().plusSeconds(30),context);
            assertThat(result.commit()).isNotEqualTo(mainA);
            assertThat(result.origin().submodules()).extracting(GitOrigin.Module::relativePath).containsExactly("lib","lib/lib");
            assertThat(result.origin().submodules().getLast().commit()).isEqualTo(leafA);
            Path fixed=root.resolve("fixed");git.materialize(copy.resolve(".git"),result.commit(),fixed);
            assertThat(Files.readString(fixed.resolve("lib/lib/leaf.h"))).isEqualTo("old leaf");
            assertThat(Files.readAllBytes(fixed.resolve("main.c"))).isEqualTo("main\r\n".getBytes(StandardCharsets.UTF_8));
            assertThat(Files.exists(fixed.resolve(".gitmodules"))).isFalse();
            assertThat(Files.exists(fixed.resolve("lib/.git"))).isFalse();
            // 原始树仍保留 gitlink 作为审计对象，但不是发布的完整托管版本。
            assertThat(trees.links(copy.resolve(".git"),mainA)).hasSize(1);
        }finally{server.stop(0);}
    }

    @Test void ordinarySourceRetainsCommitUnlessAlreadyInManagedFlatteningMode()throws Exception {
        Path directory=Files.createDirectory(root.resolve("plain")),repo=directory.resolve(".git");
        String original=plain(repo,"a.c","source",null);
        var client=mock(GitClientAdapter.class);var resolver=new GitSubmoduleResolver(client,trees,git,8,128,1000000);
        var command=command("https://example.org/main",directory);
        var normal=resolver.resolve(command,original,UUID.randomUUID(),false,Instant.now().plusSeconds(10),context);
        assertThat(normal.commit()).isEqualTo(original);assertThat(normal.origin()).isNull();verifyNoInteractions(client);
        var managed=resolver.resolve(command,original,UUID.randomUUID(),true,Instant.now().plusSeconds(10),context);
        assertThat(managed.commit()).isNotEqualTo(original);assertThat(managed.origin().submodules()).isEmpty();
        assertThat(managed.origin().expandedTree()).isEqualTo(git.tree(repo,original));
        assertThatThrownBy(()->resolver.resolve(command,original,UUID.randomUUID(),false,Instant.now().minusSeconds(1),context))
                .isInstanceOf(SubmoduleFailure.class).extracting("errorCode").isEqualTo("SOURCE_SUBMODULE_LIMIT_EXCEEDED");
        var tiny=new GitSubmoduleResolver(client,trees,git,8,128,1);
        assertThatThrownBy(()->tiny.resolve(command,original,UUID.randomUUID(),false,Instant.now().plusSeconds(10),context)).isInstanceOf(SubmoduleFailure.class);
    }

    @Test void crossOriginNeverReceivesCredentialAndClassifiesKnownFailures()throws Exception {
        for(String combined:List.of("Authentication failed; connection reset","not our ref; connection timed out")) {
            var classified=GitSubmoduleResolver.fetchFailure(new GitSyncResult(128,"",combined,"",Duration.ZERO),"SUBMODULE_FETCH","lib","a".repeat(40));
            assertThat(classified.retryable()).isFalse();assertThat(classified.details().get("reason")).isIn("AUTH_REQUIRED","COMMIT_UNAVAILABLE");
        }
        Path directory=Files.createDirectory(root.resolve("with-module")),repo=directory.resolve(".git");
        String upstream=module(repo,"https://dependency.org/lib","a".repeat(40),null);
        var credential=new cn.rvport.backend.credential.CredentialService.GitRuntimeCredential(UUID.randomUUID(),
                cn.rvport.backend.credential.CredentialKind.GIT_TOKEN,"token-user","secret-value");
        var rootCommand=new GitSyncCommand("https://example.org/main",null,null,directory,credential,Duration.ofSeconds(30),p->{},true);
        for(String error:List.of("Authentication failed","could not read username","permission denied","Connection reset","could not resolve host","connection timed out","not our ref","unadvertised object","couldn't find remote ref","not a valid object name","unknown failure [output truncated]")) {
            GitClientAdapter client=command->{assertThat(command.credential()).isNull();return new GitSyncResult(1,"",error,"",Duration.ZERO);};
            var resolver=new GitSubmoduleResolver(client,trees,git,8,128,1000000);
            try { resolver.resolve(rootCommand,upstream,UUID.randomUUID(),false,Instant.now().plusSeconds(10),context);fail("expected failure"); }
            catch(SubmoduleFailure failure) {
                assertThat(failure.retryable()).isEqualTo(List.of("Connection reset","could not resolve host","connection timed out").contains(error));
                assertThat(failure.details()).containsEntry("relativePath","lib").containsEntry("lockedCommit","a".repeat(40));
                assertThat(GitDiagnosticJson.encode(failure.details())).doesNotContain("secret-value");
            }
        }
    }

    @Test void validatesBoundsAndUsesCacheForTwoMountsWithoutCredentialLeak()throws Exception {
        var client=mock(GitClientAdapter.class);var treeApi=mock(SubmoduleTree.class);var gitApi=mock(ManagedSourceGit.class);
        String sha="a".repeat(40),child="b".repeat(40),tree="c".repeat(40);
        Path dir=Files.createDirectory(root.resolve("cached"));
        var credential=new cn.rvport.backend.credential.CredentialService.GitRuntimeCredential(UUID.randomUUID(),cn.rvport.backend.credential.CredentialKind.GIT_TOKEN,"user","secret");
        var cmd=new GitSyncCommand("https://example.org/main",null,sha,dir,credential,Duration.ofSeconds(10),null,true);
        when(treeApi.links(any(),eq(sha))).thenReturn(List.of(new SubmoduleTree.Link("one",child,"../child"),new SubmoduleTree.Link("two",child,"../child")));
        when(treeApi.links(any(),eq(child))).thenReturn(List.of());when(treeApi.commit(any(),any(),any(),any())).thenReturn(tree);
        when(treeApi.flatten(any(),any(),any())).thenReturn(tree);when(gitApi.tree(any(),any())).thenReturn(tree);
        when(client.sync(any())).thenAnswer(call->{GitSyncCommand c=call.getArgument(0);assertThat(c.credential()).isSameAs(credential);
            Files.createDirectories(c.worktreeDir().resolve(".git"));c.processRegistrar().accept(mock(Process.class));return new GitSyncResult(0,"","",child,Duration.ZERO);});
        var resolver=new GitSubmoduleResolver(client,treeApi,gitApi,8,128,1000000);
        var result=resolver.resolve(cmd,sha,UUID.randomUUID(),false,Instant.now().plusSeconds(10),context);
        assertThat(result.origin().submodules()).extracting(GitOrigin.Module::relativePath).containsExactly("one","two");verify(client,times(1)).sync(any());
        verify(context).registerLocalProcess(any(),eq(Duration.ofSeconds(2)));
        for(int[] limit:List.of(new int[]{0,1},new int[]{1,0},new int[]{1,129}))
            assertThatThrownBy(()->new GitSubmoduleResolver(client,treeApi,gitApi,limit[0],limit[1],1)).hasMessage("SOURCE_GIT_BUDGET_INVALID");
        assertThatThrownBy(()->new GitSubmoduleResolver(client,treeApi,gitApi,1,1,0)).hasMessage("SOURCE_GIT_BUDGET_INVALID");
        assertThatThrownBy(()->new GitSubmoduleResolver(client,treeApi,gitApi,8,1,1000000).resolve(cmd,sha,UUID.randomUUID(),false,Instant.now().plusSeconds(10),context))
                .isInstanceOfSatisfying(SubmoduleFailure.class,f->assertThat(f.details()).containsEntry("limitName","MODULE_COUNT").containsEntry("observed",2L));
    }

    @Test void cyclesDepthUnsafeInputsMissingCommitsAndInvalidConfigurationFailClosed()throws Exception {
        Path dir=Files.createDirectory(root.resolve("boundaries"));String a="a".repeat(40),b="b".repeat(40),c="c".repeat(40);
        var treeApi=mock(SubmoduleTree.class);var gitApi=mock(ManagedSourceGit.class);
        GitClientAdapter client=command->{try {Files.createDirectories(command.worktreeDir().resolve(".git"));} catch(java.io.IOException ex){throw new java.io.UncheckedIOException(ex);}
            return new GitSyncResult(0,"","",command.gitCommit(),Duration.ZERO);};
        var resolver=new GitSubmoduleResolver(client,treeApi,gitApi,1,128,1000000);var cmd=command("https://example.org/main",dir);
        when(treeApi.links(any(),eq(a))).thenReturn(List.of(new SubmoduleTree.Link("lib",a,"https://example.org/main")));
        assertThatThrownBy(()->resolver.resolve(cmd,a,UUID.randomUUID(),false,Instant.now().plusSeconds(10),context)).isInstanceOfSatisfying(SubmoduleFailure.class,f->assertThat(f.details()).containsEntry("reason","CYCLE"));
        when(treeApi.links(any(),eq(a))).thenReturn(List.of(new SubmoduleTree.Link("lib",b,"../child")));
        when(treeApi.links(any(),eq(b))).thenReturn(List.of(new SubmoduleTree.Link("lib",c,"../leaf")));
        assertThatThrownBy(()->resolver.resolve(cmd,a,UUID.randomUUID(),false,Instant.now().plusSeconds(10),context)).isInstanceOfSatisfying(SubmoduleFailure.class,f->assertThat(f.details()).containsEntry("reason","DEPTH"));
        when(treeApi.links(any(),eq(a))).thenReturn(List.of(new SubmoduleTree.Link("lib",b,"file:///secret")));
        assertThatThrownBy(()->resolver.resolve(cmd,a,UUID.randomUUID(),false,Instant.now().plusSeconds(10),context)).extracting("errorCode").isEqualTo("SOURCE_SUBMODULE_INPUT_REJECTED");
        when(treeApi.links(any(),eq(a))).thenThrow(new SubmoduleFailure("SOURCE_SUBMODULE_CONFIG_INVALID","DISCOVERY","",a,"invalid",false));
        assertThatThrownBy(()->resolver.resolve(cmd,a,UUID.randomUUID(),false,Instant.now().plusSeconds(10),context)).extracting("errorCode").isEqualTo("SOURCE_SUBMODULE_CONFIG_INVALID");
        reset(treeApi);when(treeApi.links(any(),eq(a))).thenReturn(List.of(new SubmoduleTree.Link("lib",b,"../child")));
        var mismatch=new GitSubmoduleResolver(command->new GitSyncResult(0,"","",c,Duration.ZERO),treeApi,gitApi,1,128,1000000);
        assertThatThrownBy(()->mismatch.resolve(cmd,a,UUID.randomUUID(),false,Instant.now().plusSeconds(10),context)).extracting("errorCode").isEqualTo("SOURCE_SUBMODULE_COMMIT_UNAVAILABLE");
    }
}
