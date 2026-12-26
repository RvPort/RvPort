package cn.rvport.backend.source.runtime;

import cn.rvport.backend.credential.CredentialKind;
import cn.rvport.backend.credential.CredentialService;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
public class ProcessGitClientAdapter implements GitClientAdapter {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(GitSyncCommand.DEFAULT_TIMEOUT_SECONDS);
    private final ProcessStarter processStarter;

    public ProcessGitClientAdapter() {
        this(ProcessGitClientAdapter::startProcess);
    }

    ProcessGitClientAdapter(ProcessStarter processStarter) {
        this.processStarter = processStarter;
    }

    @Override
    public GitSyncResult sync(GitSyncCommand command) {
        Instant startedAt = Instant.now();
        Path askPassDir = null;
        Path askPassScript = null;
        try {
            CredentialService.GitRuntimeCredential credential = command.credential();
            if (credential != null) {
                askPassDir = Files.createTempDirectory("rvport-git-askpass-");
                askPassScript = createAskPassScript(askPassDir);
            }
            List<String> stdout = new ArrayList<>();
            List<String> stderr = new ArrayList<>();
            int exitCode = runClone(command, askPassScript, stdout, stderr);
            if (exitCode == 0 && !command.objectsOnly() && command.gitCommit() != null && !command.gitCommit().isBlank()) {
                exitCode = run(List.of("git", "-C", command.worktreeDir().toString(), "checkout", "--detach", command.gitCommit()),
                        command, askPassScript, stdout, stderr);
            }
            String actualCommit = "";
            if (exitCode == 0) {
                String revision = command.objectsOnly() && command.gitCommit() != null ? command.gitCommit() : "HEAD";
                if (revision.startsWith("-")) throw new GitRuntimeException("Git 提交参数无效", null);
                ProcessResult revParse = runProcess(command.objectsOnly()
                        ? List.of("git", "-C", command.worktreeDir().toString(), "rev-parse", "--verify", revision + "^{commit}")
                        : List.of("git", "-C", command.worktreeDir().toString(), "rev-parse", "HEAD"),
                        command, askPassScript);
                // 对象不在公开分支历史内时，只按锁定 SHA 获取，不回退到分支 HEAD。
                if (revParse.exitCode()!=0 && command.objectsOnly() && revision.matches("[0-9a-f]{40}([0-9a-f]{24})?")) {
                    int fetch=run(List.of("git","-C",command.worktreeDir().toString(),"fetch","--no-tags","--no-write-fetch-head","--",command.gitUrl(),revision),
                            command,askPassScript,stdout,stderr);
                    if(fetch==0)revParse=runProcess(List.of("git","-C",command.worktreeDir().toString(),"rev-parse","--verify",revision+"^{commit}"),command,askPassScript);
                }
                stdout.add(revParse.stdout());
                stderr.add(revParse.stderr());
                exitCode = revParse.exitCode();
                if (exitCode == 0) {
                    actualCommit = revParse.stdout().trim();
                }
            }
            return new GitSyncResult(
                    exitCode,
                    boundedJoin(List.of(sanitize(boundedJoin(stdout), command))),
                    boundedJoin(List.of(sanitize(boundedJoin(stderr), command))),
                    actualCommit,
                    Duration.between(startedAt, Instant.now())
            );
        } catch (IOException ex) {
            throw new GitRuntimeException("Git 执行准备失败", ex);
        } finally {
            deleteQuietly(askPassScript);
            deleteQuietly(askPassDir);
        }
    }

    private String boundedJoin(List<String> parts) {
        String joined=String.join(System.lineSeparator(),parts);
        String marker="\n[output truncated]";
        String content=joined.endsWith(marker)?joined.substring(0,joined.length()-marker.length()):joined;
        byte[] bytes=content.getBytes(StandardCharsets.UTF_8);
        if(bytes.length<=65536)return joined;
        int end=65536;
        while(end>0 && (bytes[end]&0xc0)==0x80)end--;
        return new String(bytes,0,end,StandardCharsets.UTF_8)+marker;
    }

    private int runClone(GitSyncCommand command, Path askPassScript, List<String> stdout, List<String> stderr) {
        List<String> args = new ArrayList<>();
        args.add("git");
        args.add("clone");
        args.add("--no-tags");
        if (command.objectsOnly()) args.add("--no-checkout");
        if (command.gitBranch() != null && !command.gitBranch().isBlank()) {
            args.add("--branch");
            args.add(command.gitBranch());
        }
        if (command.gitUrl().startsWith("-")) throw new GitRuntimeException("Git 地址参数无效", null);
        args.add(command.gitUrl());
        args.add(command.worktreeDir().toString());
        return run(args, command, askPassScript, stdout, stderr);
    }

    private int run(List<String> args, GitSyncCommand command, Path askPassScript, List<String> stdout, List<String> stderr) {
        ProcessResult result = runProcess(args, command, askPassScript);
        stdout.add(result.stdout());
        stderr.add(result.stderr());
        return result.exitCode();
    }

    private ProcessResult runProcess(List<String> args, GitSyncCommand command, Path askPassScript) {
        Process process = null;
        var collectors=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try {
            process = processStarter.start(args, environment ->
                    prepareEnvironment(environment, command.credential(), askPassScript));
            if (command.processRegistrar() != null) {
                command.processRegistrar().accept(process);
            }
            Process running = process;
            CompletableFuture<String> stdoutFuture = CompletableFuture.supplyAsync(() -> readAll(running.getInputStream()),collectors);
            CompletableFuture<String> stderrFuture = CompletableFuture.supplyAsync(() -> readAll(running.getErrorStream()),collectors);
            boolean finished = process.waitFor(timeout(command).toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                return new ProcessResult(124, stdoutFuture.join(), append(stderrFuture.join(), "Git 命令执行超时"));
            }
            String stdout=stdoutFuture.join(),stderr=stderrFuture.join();
            int code=stdout.contains("[output collection failed]") || stderr.contains("[output collection failed]") ? 125 : process.exitValue();
            return new ProcessResult(code, stdout, stderr);
        } catch (IOException ex) {
            throw new GitRuntimeException("Git 命令启动失败", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new GitRuntimeException("Git 命令被中断", ex);
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            collectors.shutdownNow();
        }
    }

    private void prepareEnvironment(Map<String, String> environment, CredentialService.GitRuntimeCredential credential, Path askPassScript) {
        environment.keySet().removeIf(key -> key.startsWith("GIT_") || key.equals("SSH_ASKPASS") || key.startsWith("RVPORT_GIT_"));
        environment.put("GIT_CONFIG_NOSYSTEM", "1");
        environment.put("GIT_CONFIG_GLOBAL", "/dev/null");
        String[][] settings = {{"core.hooksPath", "/dev/null"}, {"credential.helper", ""}, {"http.followRedirects", "false"},
                {"protocol.allow", "never"}, {"protocol.http.allow", "always"}, {"protocol.https.allow", "always"},
                {"protocol.ssh.allow", "always"}, {"core.attributesFile", "/dev/null"}, {"submodule.recurse", "false"}};
        environment.put("GIT_CONFIG_COUNT", Integer.toString(settings.length));
        for (int i = 0; i < settings.length; i++) {
            environment.put("GIT_CONFIG_KEY_" + i, settings[i][0]); environment.put("GIT_CONFIG_VALUE_" + i, settings[i][1]);
        }
        environment.put("GIT_TERMINAL_PROMPT", "0");
        if (credential == null) {
            return;
        }
        String username = credential.username() == null || credential.username().isBlank() ? "oauth2" : credential.username();
        if (credential.kind() == CredentialKind.GIT_TOKEN && (credential.username() == null || credential.username().isBlank())) {
            username = "oauth2";
        }
        environment.put("GIT_ASKPASS", askPassScript.toString());
        environment.put("RVPORT_GIT_USERNAME", username);
        environment.put("RVPORT_GIT_PASSWORD", credential.secret());
    }

    private Path createAskPassScript(Path directory) throws IOException {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path script = directory.resolve(windows ? "askpass.cmd" : "askpass.sh");
        String content = windows ? windowsAskPass() : unixAskPass();
        Files.writeString(script, content, StandardCharsets.UTF_8);
        if (!windows) {
            script.toFile().setExecutable(true, true);
        }
        return script;
    }

    private String windowsAskPass() {
        return "@echo off\r\n"
                + "echo %* | findstr /I \"Username\" >nul\r\n"
                + "if %errorlevel%==0 (\r\n"
                + "  echo %RVPORT_GIT_USERNAME%\r\n"
                + ") else (\r\n"
                + "  echo %RVPORT_GIT_PASSWORD%\r\n"
                + ")\r\n";
    }

    private String unixAskPass() {
        return "#!/bin/sh\n"
                + "case \"$1\" in\n"
                + "  *Username*) printf '%s\\n' \"$RVPORT_GIT_USERNAME\" ;;\n"
                + "  *) printf '%s\\n' \"$RVPORT_GIT_PASSWORD\" ;;\n"
                + "esac\n";
    }

    private Duration timeout(GitSyncCommand command) {
        return command.timeout() == null ? DEFAULT_TIMEOUT : command.timeout();
    }

    private String sanitize(String value, GitSyncCommand command) {
        if (value == null) {
            return "";
        }
        String sanitized = value;
        CredentialService.GitRuntimeCredential credential = command.credential();
        if (credential != null && credential.secret() != null && !credential.secret().isBlank()) {
            sanitized = sanitized.replace(credential.secret(), "****");
            // 有界采集恰好截断秘密时，尾部的秘密前缀也不得落盘。
            int marker = sanitized.indexOf("\n[output truncated]");
            if (marker >= 0) {
                String head = sanitized.substring(0, marker), secret = credential.secret();
                for (int length = Math.min(head.length(), secret.length() - 1); length > 0; length--) {
                    if (head.endsWith(secret.substring(0, length))) { sanitized = head.substring(0, head.length() - length) + "****\n[output truncated]"; break; }
                }
            }
        }
        if (command.worktreeDir() != null) {
            sanitized = sanitized
                    .replace(command.worktreeDir().toString(), "<worktree>")
                    .replace(command.worktreeDir().toAbsolutePath().normalize().toString(), "<worktree>");
        }
        return sanitized.replaceAll("(?i)(https?://)[^\\s/@]+@", "$1<redacted>@")
                .replaceAll("(?i)(authorization[=:]\\s*)[^\\r\\n]+", "$1<redacted>")
                .replaceAll("(?i)([?&](?:token|access_token|password|secret)=)[^&\\s]+", "$1<redacted>");
    }

    private String readAll(InputStream inputStream) {
        try (inputStream; var output = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int count; boolean truncated = false;
            while ((count = inputStream.read(buffer)) != -1) {
                int keep = Math.min(count, 65536 - output.size());
                output.write(buffer, 0, keep); truncated |= keep < count;
            }
            return output.toString(StandardCharsets.UTF_8) + (truncated ? "\n[output truncated]" : "");
        } catch (IOException ex) {
            return "[output collection failed]";
        }
    }

    private String append(String current, String next) {
        if (current == null || current.isBlank()) {
            return next;
        }
        return current + System.lineSeparator() + next;
    }

    private void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 临时凭据文件删除失败不应覆盖 Git 执行结果。
        }
    }

    private static Process startProcess(List<String> args, EnvironmentConfigurer environmentConfigurer) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(args);
        builder.redirectErrorStream(false);
        environmentConfigurer.configure(builder.environment());
        return builder.start();
    }

    @FunctionalInterface
    interface ProcessStarter {
        Process start(List<String> args, EnvironmentConfigurer environmentConfigurer) throws IOException;
    }

    @FunctionalInterface
    interface EnvironmentConfigurer {
        void configure(Map<String, String> environment);
    }

    private record ProcessResult(int exitCode, String stdout, String stderr) {
    }
}
