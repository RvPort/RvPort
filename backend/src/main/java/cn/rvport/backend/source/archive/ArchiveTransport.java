package cn.rvport.backend.source.archive;

import cn.rvport.backend.source.runtime.*;
import cn.rvport.backend.source.submodule.SubmoduleFailure;
import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** 匿名、固定目的地址、禁用跳转。管理员可显式信任一个内网 HTTP 镜像的精确 IPv4 来源。 */
final class ArchiveTransport implements GitClientAdapter {
    private final String mirror;
    interface Lookup { InetAddress[] addresses(String host) throws UnknownHostException; }
    private final Lookup lookup;
    ArchiveTransport(String mirror) { this(mirror, InetAddress::getAllByName); }
    ArchiveTransport(String mirror,Lookup lookup) { this.mirror=mirror; this.lookup=lookup; }

    private static SubmoduleFailure denied() {
        return new SubmoduleFailure("SOURCE_SUBMODULE_INPUT_REJECTED","SUBMODULE_FETCH","",null,"DESTINATION_DENIED",false);
    }

    static boolean publicAddress(InetAddress ip) {
        if (!(ip instanceof Inet4Address)) return false;
        int a=ip.getAddress()[0]&255, b=ip.getAddress()[1]&255;
        return switch(a) {
            case 0,10,127 -> false;
            case 100 -> b<64 || b>127;
            case 169 -> b!=254;
            case 172 -> b<16 || b>31;
            case 192 -> b!=168 && b!=0 && b!=88;
            case 198 -> b!=18 && b!=19 && b!=51;
            case 203 -> b!=0;
            default -> a<224;
        };
    }

    String pin(URI uri) throws UnknownHostException {
        String host=uri.getHost();
        if (uri.getUserInfo()!=null || host==null || uri.getRawPath().contains("%")) throw denied();
        if (mirror.equals("http://"+uri.getRawAuthority()) && uri.getScheme().equals("http")
                && host.matches("[0-9]+(?:\\.[0-9]+){3}") && uri.getPort()>0) {
            return host+":"+uri.getPort()+":"+host;
        }
        if (!uri.getScheme().equals("https") || uri.getPort()!=-1 && uri.getPort()!=443
                || !host.matches("[a-z0-9.-]+\\.[a-z]{2,}")) throw denied();
        for (InetAddress ip:lookup.addresses(host)) {
            if (publicAddress(ip)) return host+":443:"+ip.getHostAddress();
        }
        throw denied();
    }

    @Override public GitSyncResult sync(GitSyncCommand command) {
        Path repo=command.worktreeDir().resolve(".git");
        try {
            URI uri=URI.create(command.gitUrl());
            String pin=pin(uri);
            Files.createDirectories(repo.getParent());
            var git=new cn.rvport.backend.source.baseline.ManagedGitProcess();
            new cn.rvport.backend.source.baseline.ManagedSourceGit(git).initialize(repo);
            var builder=new ProcessBuilder("git","--git-dir="+repo,"-c","core.hooksPath=/dev/null",
                    "-c","protocol.allow=never","-c","protocol."+uri.getScheme()+".allow=always",
                    "-c","http.followRedirects=false","-c","http.curloptResolve="+pin,
                    "-c","fetch.fsckObjects=true","fetch","--no-tags","--no-recurse-submodules",
                    "--no-write-fetch-head","--depth=1","--",uri.toASCIIString(),command.gitCommit());
            var env=builder.environment();
            env.clear();
            env.putAll(Map.of("PATH","/usr/bin:/bin","HOME",repo.toString(),"GIT_TERMINAL_PROMPT","0",
                    "GIT_CONFIG_NOSYSTEM","1","GIT_CONFIG_GLOBAL","/dev/null","LC_ALL","C"));
            Process child=builder.redirectErrorStream(true).start();
            try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
                try {
                    command.processRegistrar().accept(child);
                    var output=pool.submit(()->{
                        byte[] bytes=child.getInputStream().readNBytes(65537);
                        if (bytes.length>65536) {
                            child.descendants().forEach(ProcessHandle::destroyForcibly);
                            child.destroyForcibly();
                            throw new IOException("SOURCE_GIT_OUTPUT_TOO_LARGE");
                        }
                        return bytes;
                    });
                    if (!child.waitFor(command.timeout().toMillis(),TimeUnit.MILLISECONDS)) {
                        throw new SubmoduleFailure("SOURCE_SUBMODULE_LIMIT_EXCEEDED","SUBMODULE_FETCH","",
                                command.gitCommit(),"TOTAL_TIME",false);
                    }
                    String sha=child.exitValue()==0 ? new String(git.run(repo,null,128,"rev-parse","--verify",
                            command.gitCommit()+"^{commit}")).strip() : null;
                    return new GitSyncResult(child.exitValue(),"",new String(output.get()),sha,Duration.ZERO);
                } finally {
                    child.descendants().forEach(ProcessHandle::destroyForcibly);
                    child.destroyForcibly();
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new GitRuntimeException("Interrupted",null);
        } catch (IOException | ExecutionException | IllegalStateException ex) {
            throw new GitRuntimeException("Anonymous fetch failed",null);
        }
    }
}
