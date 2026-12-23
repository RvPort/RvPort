package cn.rvport.backend.source.archive;

import static org.assertj.core.api.Assertions.*;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.source.baseline.*;
import cn.rvport.backend.source.runtime.*;
import cn.rvport.backend.source.submodule.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.zip.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ArchivePreparationTests {
    @TempDir Path tmp;
    final ManagedGitProcess process=new ManagedGitProcess();
    final ManagedSourceGit git=new ManagedSourceGit(process);
    final SubmoduleTree trees=new SubmoduleTree(process,git);
    final SourceArchiveExtractor extractor=new SourceArchiveExtractor();
    final List<String> calls=new ArrayList<>();
    final String url="https://example.org/dep.git";
    Path src,zip,work;
    final Map<String,Path> repos=new HashMap<>();
    GitClientAdapter client=command->{
        calls.add(command.gitUrl()+"@"+command.gitCommit());
        assertThat(command.credential()).isNull();
        Path path=command.worktreeDir().resolve(".git");
        try { git.initialize(path); } catch(IOException e){throw new UncheckedIOException(e);}
        trees.importObjects(path,repos.get(command.gitUrl()),command.gitCommit());
        return new GitSyncResult(0,"","",command.gitCommit(),Duration.ZERO);
    };

    @BeforeEach void setup() throws Exception {
        src=Files.createDirectory(tmp.resolve("src"));
        zip=tmp.resolve("input.zip");
        work=tmp.resolve("work");
        Files.writeString(src.resolve("main.c"),"modified");
    }

    String config(String path,String remote) {
        return "[submodule \""+path+"\"]\n path = "+path+"\n url = "+remote+"\n";
    }

    String run(Path repo,String input,String... args) {
        return new String(process.run(repo,input.getBytes(),8192,args)).trim();
    }

    String parent(Path repo,String config,String child,String sub) throws Exception {
        git.initialize(repo);
        String blob=run(repo,config,"hash-object","-w","--stdin");
        String tree=run(repo,"100644 blob "+blob+"\t.gitmodules\n160000 commit "+child+"\t"+sub+"\n","mktree");
        String commit=run(repo,"parent\n","commit-tree",tree);
        run(repo,"","update-ref","refs/heads/main",commit);
        Files.writeString(repo.resolve("HEAD"),"ref: refs/heads/main\n");
        return commit;
    }

    String upstream(String remote) throws Exception {
        Path repo=tmp.resolve("remote"+repos.size());
        Path dir=Files.createDirectory(tmp.resolve("payload"+repos.size()));
        git.initialize(repo);
        repos.put(remote,repo);
        Path file=Files.writeString(dir.resolve("dep.h"),"A");
        String a=git.prepare(repo,dir,null,"locked").commit();
        Files.writeString(file,"B");
        String b=git.prepare(repo,dir,a,"new").commit();
        git.alignHead(repo,b);
        return a;
    }

    void archive() throws Exception {
        try (var out=new ZipOutputStream(Files.newOutputStream(zip));var paths=Files.walk(src)) {
            for(Path file:paths.filter(Files::isRegularFile).toList()){
                out.putNextEntry(new ZipEntry(src.relativize(file).toString()));
                Files.copy(file,out);
                out.closeEntry();
            }
        }
        extractor.extract(zip,"in.zip",work);
    }
    void prepare() throws Exception {
        var resolver=new GitSubmoduleResolver(client,trees,git,8,128,1L<<27);
        new ArchivePreparation(extractor,git,process,trees,resolver,client).prepare(work,zip,"in.zip");
        try(var files=Files.list(tmp)){
            assertThat(files.noneMatch(f->f.getFileName().toString().startsWith(".archive-"))).isTrue();
        }
    }

    @Test void preservesLocalWorkAndNestedDeclarationsWithoutNetwork() throws Exception {
        var folder=Files.createDirectories(src.resolve("project/dep/child"));
        Files.writeString(folder.resolve(".git"),"gitdir: /outside");
        Files.writeString(folder.resolve("new.h"),"user edit");
        Files.writeString(src.resolve("project/.gitmodules"),"# keep\n"+config("dep","../relative"));
        Files.writeString(src.resolve("project/dep/.gitmodules"),config("child",url));
        Files.writeString(src.resolve("project/.git"),"not git");
        archive(); prepare();
        assertThat(work.resolve("project/dep/child/new.h")).hasContent("user edit");
        assertThat(work.resolve("project/dep/.gitmodules")).doesNotExist();
        assertThat(work.resolve("project/.gitmodules")).hasContent("# keep");
        assertThat(calls).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings={"loose","packed","detached"})
    void lockedVersionAndSharedCache(String mode) throws Exception {
        String a=upstream(url);
        String config=config("dep",url);
        Path repo=src.resolve(".git");
        String commit=parent(repo,config,a,"dep");
        if(mode.equals("packed")) {
            run(repo,"","repack","-ad");
            run(repo,"","prune-packed");
            run(repo,"","pack-refs","--all");
        }
        if(mode.equals("detached")) Files.writeString(repo.resolve("HEAD"),commit);
        Files.writeString(src.resolve(".gitmodules"),config);
        Files.writeString(repo.resolve("config"),"[include]\n path = /unavailable\n[core]\n hooksPath = /bad");
        Path marker=tmp.resolve("untrusted");
        String hook="#!/bin/sh\ntouch "+marker+"\n";
        Files.writeString(Files.createDirectories(repo.resolve("hooks")).resolve("post-checkout"),hook);
        Files.writeString(repo.resolve("config"),"[filter \"test\"]\n clean = touch "+marker+"\n[include]\n path=/unavailable\n");
        Files.writeString(src.resolve(".gitattributes"),"*.c filter=test\n");
        Files.writeString(Files.createDirectories(repo.resolve("objects/info")).resolve("alternates"),"/bad");
        Files.writeString(Files.createDirectories(src.resolve("dep")).resolve(".git"),"gitdir: /untrusted");
        archive();prepare();
        assertThat(calls).containsExactly(url+"@"+a);
        assertThat(work.resolve("dep/dep.h")).hasContent("A");
        assertThat(work.resolve(".gitmodules")).doesNotExist();
        assertThat(work.resolve(".git")).doesNotExist();
        assertThat(work.resolve("main.c")).hasContent("modified");
        Path managed=tmp.resolve("managed");
        git.initialize(managed);
        var baseline=git.prepare(managed,work,null,"new baseline");
        assertThat(run(managed,"","rev-list","--count",baseline.commit())).isEqualTo("1");
        assertThat(git.prepare(managed,work,baseline.commit(),"same").changed()).isFalse();
        assertThat(marker).doesNotExist();
    }

    @Test void localPointerAndNestedRemoteAreResolvedAgainstDirectParent() throws Exception {
        String childUrl="https://example.org/child.git";
        String child=upstream(childUrl);
        Path intermediate=tmp.resolve("intermediate");
        String a=parent(intermediate,config("leaf","../child.git"),child,"leaf");
        repos.put(url,intermediate);
        Path dep=Files.createDirectory(src.resolve("dep"));
        Files.writeString(src.resolve(".gitmodules"),config("dep",url));
        Files.writeString(dep.resolve(".git"),"gitdir: ../.git/modules/dep");
        Files.writeString(dep.resolve("local"),"local");
        Files.writeString(dep.resolve(".gitmodules"),config("missing",url));
        parent(src.resolve(".git/modules/dep"),config("missing",url),a,"missing");
        archive();prepare();
        assertThat(work.resolve("dep/local")).hasContent("local");
        assertThat(work.resolve("dep/missing/leaf/dep.h")).hasContent("A");
        assertThat(calls).containsExactly(url+"@"+a,childUrl+"@"+child);
    }

    @Test void noMetadataOrBase() throws Exception {
        Files.writeString(src.resolve(".gitmodules"),config("dep",url));
        archive(); rejected("INVALID_PARENT");
        Files.writeString(work.resolve(".gitmodules"),config("dep","../relative.git"));
        rejected("MISSING_BASE_URL");
        assertThat(calls).isEmpty();
    }

    void rejected(String reason) {
        assertThatThrownBy(this::prepare).isInstanceOfSatisfying(ApiException.class,e->{
            assertThat(e.details()).containsEntry("reason",reason).containsKeys("messageEn","phase");
            assertThat(e.getMessage()).doesNotContain(tmp.toString());
        });
    }

    @Test void inconsistentOrCorruptLocks() throws Exception {
        Path repo=src.resolve(".git");
        parent(repo,config("dep",url),upstream(url),"dep");
        Files.writeString(src.resolve(".gitmodules"),config("dep",url+"2"));
        archive();rejected("SOURCE_MISMATCH");
        Files.writeString(work.resolve(".gitmodules"),config("other",url));
        rejected("MISSING_GITLINK");
        Files.writeString(repo.resolve("HEAD"),"ref: refs/heads/../../bad");
        archive();rejected("INVALID_PARENT");
        assertThat(calls).isEmpty();
    }

    @Test void invalidConfigurationAndConflicts() throws Exception {
        archive();
        for(String config:List.of(config("../bad",url),config("main.c",url),config("a",url)+config("a/b",url),
                config("x","file:///tmp/local"),config("x",url)+" update = !bad\n",config("dep",url)+" path=dup\n")){
            Files.writeString(work.resolve(".gitmodules"),config);
            rejected("INVALID_CONFIGURATION");
        }
        assertThat(calls).isEmpty();
    }

    @Test void fetchErrorAndNoUnverifiedCommit() throws Exception {
        String a=upstream(url);
        parent(src.resolve(".git"),config("dep",url),a,"dep");
        Files.writeString(src.resolve(".gitmodules"),config("dep",url));
        archive();
        client=c->new GitSyncResult(0,"","","0".repeat(40),Duration.ZERO);
        rejected("COMMIT_MISMATCH");
        client=c->new GitSyncResult(1,"","authentication failed secret","",Duration.ZERO);
        rejected("AUTH_REQUIRED");
        assertThat(work.resolve("dep")).doesNotExist();
    }

    @Test void transportAndLimits() throws Exception {
        var transport=new ArchiveTransport("http://127.0.0.1:8000");
        assertThat(transport.pin(URI.create("http://127.0.0.1:8000/repo"))).isEqualTo("127.0.0.1:8000:127.0.0.1");
        for(String u:List.of("file:///x","https://127.0.0.1/x","http://host.example/x","https://a@x.org/x",
                "https://host.test:1234/x","https://host.test/x%20y","https://localhost/x"))
            assertThatThrownBy(()->transport.pin(URI.create(u))).isInstanceOf(SubmoduleFailure.class);
        for(String addr:List.of("::1","127.0.0.1","169.254.169.254","172.16.1.1","10.0.0.3","192.168.1.2",
                "100.64.0.1","198.18.0.1","203.0.113.1","224.0.0.1","0.0.0.0"))
            assertThat(ArchiveTransport.publicAddress(InetAddress.getByName(addr))).isFalse();
        for(String addr:List.of("1.1.1.1","100.63.0.1","100.128.1.1","169.1.0.1","172.32.1.1","172.15.1.1","192.1.0.1","198.1.0.1","203.1.0.1"))
            assertThat(ArchiveTransport.publicAddress(InetAddress.getByName(addr))).isTrue();
        for(String reason:List.of("TOTAL_TIME","CACHE_BYTES")){
            var e=ArchivePreparation.diagnostic(new SubmoduleFailure("SOURCE_SUBMODULE_LIMIT_EXCEEDED","SUBMODULE_FETCH","x",null,reason,false));
            assertThat(e.status().value()).isEqualTo(reason.equals("TOTAL_TIME")?504:413);
        }
    }

    @Test void pinsOnlyApprovedRemoteAddresses() throws Exception {
        ArchiveTransport allowed=new ArchiveTransport("",host->new InetAddress[]{
                InetAddress.getByName("127.0.0.1"),InetAddress.getByName("192.1.1.1")});
        assertThat(allowed.pin(URI.create("https://git.example:443/project"))).isEqualTo("git.example:443:192.1.1.1");
        var blocked=new ArchiveTransport("",host->new InetAddress[]{InetAddress.getByName("192.168.1.1")});
        assertThatThrownBy(()->blocked.pin(URI.create("https://git.example/project"))).isInstanceOf(SubmoduleFailure.class);
        for(String address:List.of("http://git.example:8000","http://127.0.0.1")) {
            var mirror=new ArchiveTransport(address);
            assertThatThrownBy(()->mirror.pin(URI.create(address+"/p"))).isInstanceOf(SubmoduleFailure.class);
        }
        for(String addr:List.of("192.0.0.2","192.88.0.1","198.19.1.1","198.51.100.2"))
            assertThat(ArchiveTransport.publicAddress(InetAddress.getByName(addr))).isFalse();
    }

    @Test void invalidHeadAndAmbiguousPackedReferences() throws Exception {
        Path h=src.resolve("HEAD");
        Files.writeString(h,"x".repeat(4097));
        assertThatThrownBy(()->ArchiveLocks.head(src)).isInstanceOf(IOException.class);
        Files.writeString(h,"invalid");
        assertThatThrownBy(()->ArchiveLocks.head(src)).isInstanceOf(IOException.class);
        Files.writeString(h,"ref: refs/heads/abc");
        Files.writeString(src.resolve("packed-refs"),("0".repeat(40)+" refs/heads/abc\n").repeat(2));
        assertThatThrownBy(()->ArchiveLocks.head(src)).isInstanceOf(IOException.class);
    }

    @Test void unsafeMissingParentMappingAndRelativeChildren() throws Exception {
        Path dep=Files.createDirectory(src.resolve("dep"));
        Files.writeString(src.resolve(".gitmodules"),config("dep",url));
        Files.writeString(dep.resolve(".gitmodules"),config("child","./child"));
        for(String pointer:List.of("garbage","gitdir: /tmp/elsewhere")){
            Files.writeString(dep.resolve(".git"),pointer);
            archive();rejected("INVALID_PARENT");
        }
        assertThat(calls).isEmpty();
    }

    @Test void duplicateMountsUseOneTransferAndCountBoth() throws Exception {
        String a=upstream(url);
        String config=config("a",url)+config("b",url);
        Path repo=src.resolve(".git");
        git.initialize(repo);
        String blob=run(repo,config,"hash-object","-w","--stdin");
        String tree=run(repo,"100644 blob "+blob+"\t.gitmodules\n160000 commit "+a+"\ta\n160000 commit "+a+"\tb\n","mktree");
        Files.writeString(repo.resolve("HEAD"),run(repo,"parent\n","commit-tree",tree));
        Files.writeString(src.resolve(".gitmodules"),config);
        archive();prepare();
        assertThat(calls).containsExactly(url+"@"+a);
        assertThat(work.resolve("a/dep.h")).hasContent("A");
        assertThat(work.resolve("b/dep.h")).hasContent("A");
        var resolver=new GitSubmoduleResolver(client,trees,git,1,1,1L<<27);
        try(var session=resolver.new ArchiveSession(tmp,Instant.now().plusSeconds(60),client)){
            session.count("a",1);
            assertThatThrownBy(()->session.count("b",1)).isInstanceOf(SubmoduleFailure.class);
            assertThatThrownBy(()->session.count("a/child",2)).isInstanceOf(SubmoduleFailure.class);
        }
    }

    @Test void configurationAndFinalTreeValidation() throws Exception {
        archive();
        var resolver=new GitSubmoduleResolver(client,trees,git,8,128,1L<<27);
        new ArchivePreparation(extractor,git,process,trees,resolver,"").prepare(work,zip,"in.zip");
        Files.delete(work.resolve("main.c"));
        Path config=Files.writeString(work.resolve(".gitmodules"),"   \n");
        assertThatThrownBy(this::prepare).isInstanceOf(SourceArchiveException.class);
        Files.writeString(config,"a".repeat(1024*1024+1));
        rejected("INVALID_CONFIGURATION");
        Files.delete(config);
        Files.createDirectory(config);
        rejected("INVALID_CONFIGURATION");
        Files.delete(config);
        Files.writeString(config,"[submodule \"dep\"]\npath=dep\n");
        rejected("INVALID_CONFIGURATION");
        Files.writeString(config,config("dep",url));
        assertThat(ArchivePreparation.diagnostic(new SubmoduleFailure("SOURCE_SUBMODULE_INPUT_REJECTED",
                "SUBMODULE_FETCH","",null,"DESTINATION_DENIED",false)).status().value()).isEqualTo(422);
    }
}
