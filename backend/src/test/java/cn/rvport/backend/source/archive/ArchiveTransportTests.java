package cn.rvport.backend.source.archive;

import static org.assertj.core.api.Assertions.*;
import cn.rvport.backend.source.baseline.*;
import cn.rvport.backend.source.runtime.GitSyncCommand;
import cn.rvport.backend.source.submodule.SubmoduleFailure;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArchiveTransportTests {
    @TempDir Path root;
    final AtomicInteger requests=new AtomicInteger();
    final AtomicInteger redirected=new AtomicInteger();

    private void serve(HttpExchange x) throws IOException {
        try (x) {
            requests.incrementAndGet();
            if (x.getRequestURI().getPath().startsWith("/redirect/")) {
                x.getResponseHeaders().set("Location","/forbidden/");
                x.sendResponseHeaders(302,-1);
                return;
            }
            if (x.getRequestURI().getPath().startsWith("/forbidden/")) {
                redirected.incrementAndGet();
                x.sendResponseHeaders(403,-1);
                return;
            }
            var pb=new ProcessBuilder("git","http-backend");
            byte[] bytes=x.getRequestBody().readAllBytes();
            pb.environment().putAll(Map.of("GIT_PROJECT_ROOT",root.toString(),"GIT_HTTP_EXPORT_ALL","1",
                    "REQUEST_METHOD",x.getRequestMethod(),"PATH_INFO",x.getRequestURI().getPath(),
                    "QUERY_STRING",Objects.toString(x.getRequestURI().getQuery(),""),
                    "CONTENT_TYPE",Objects.toString(x.getRequestHeaders().getFirst("Content-Type"),""),
                    "CONTENT_LENGTH",String.valueOf(bytes.length)));
            Process p=pb.start();
            try(var stream=p.getOutputStream()){ stream.write(bytes); }
            var response=p.getInputStream().readAllBytes();
            String raw=new String(response,java.nio.charset.StandardCharsets.ISO_8859_1);
            int end=raw.indexOf("\r\n\r\n");
            for (String header:raw.substring(0,end).split("\r\n")) {
                String[] pair=header.split(": ",2);
                x.getResponseHeaders().set(pair[0],pair[1]);
            }
            int size=response.length-end-4;
            x.sendResponseHeaders(200,size);
            x.getResponseBody().write(response,end+4,size);
        }
    }

    @Test void realAnonymousFetchUsesOnlyLockedCommitAndRejectsRedirect() throws Exception {
        var proc=new ManagedGitProcess();
        var git=new ManagedSourceGit(proc);
        Path repo=root.resolve("dep.git"),src=Files.createDirectory(root.resolve("src"));
        git.initialize(repo);
        proc.run(repo,null,128,"config","uploadpack.allowAnySHA1InWant","true");
        Path header=Files.writeString(src.resolve("a.h"),"locked");
        String a=git.prepare(repo,src,null,"locked").commit();
        Files.writeString(header,"branch advanced");
        git.alignHead(repo,git.prepare(repo,src,a,"later").commit());
        var http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
        http.createContext("/",this::serve);
        http.start();
        try {
            String base="http://127.0.0.1:"+http.getAddress().getPort();
            var transport=new ArchiveTransport(base);
            var cmd=new GitSyncCommand(base+"/dep.git",null,a,root.resolve("fetched"),null,Duration.ofSeconds(10),p->{},true);
            assertThatThrownBy(()->new ArchiveTransport("").sync(cmd)).isInstanceOf(SubmoduleFailure.class);
            assertThat(requests.get()).isZero();
            var result=transport.sync(cmd);
            assertThat(result.exitCode()).as(result.stderr()).isZero();
            assertThat(result.actualCommit()).isEqualTo(a);
            git.materialize(cmd.worktreeDir().resolve(".git"),a,root.resolve("out"));
            assertThat(root.resolve("out/a.h")).hasContent("locked");
            assertThat(requests.get()).isGreaterThan(0);
            var bad=new GitSyncCommand(base+"/redirect",null,a,root.resolve("redirect"),null,Duration.ofSeconds(10),p->{},true);
            assertThat(transport.sync(bad).exitCode()).isNotZero();
            assertThat(redirected.get()).isZero();
        } finally { http.stop(0); }
    }
}
