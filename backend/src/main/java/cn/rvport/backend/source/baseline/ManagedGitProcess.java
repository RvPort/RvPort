package cn.rvport.backend.source.baseline;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** 只供平台构造参数调用；无 shell，忽略全局配置、替换对象与交互凭据。 */
@Component
public class ManagedGitProcess {
    private record Tracking(java.util.function.Consumer<Process> register, Runnable check) { }
    private static final ThreadLocal<Tracking> TRACKING = new ThreadLocal<>();

    /** 导入调用链的对象命令与网络命令共用 attempt 和截止时间，其他业务不受影响。 */
    public static AutoCloseable track(java.util.function.Consumer<Process> register, Runnable check) {
        Tracking previous = TRACKING.get();
        TRACKING.set(new Tracking(register, check));
        return () -> { if (previous == null) TRACKING.remove(); else TRACKING.set(previous); };
    }
    public byte[] run(Path repository, byte[] input, int maxOutputBytes, String... arguments) {
        return run(repository,input,maxOutputBytes,Duration.ofSeconds(30),arguments);
    }

    byte[] run(Path repository, byte[] input, int maxOutputBytes, Duration timeout, String... arguments) {
        Tracking tracking = TRACKING.get();
        if (tracking != null) tracking.check.run();
        if(maxOutputBytes<1 || timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("SOURCE_GIT_BUDGET_INVALID");
        var command=new ArrayList<>(List.of("git","--no-replace-objects","-c","core.hooksPath=/dev/null",
                "-c","core.attributesFile=/dev/null","-c","credential.helper=","-c","protocol.allow=never",
                "-c","protocol.file.allow=always","-c","core.autocrlf=false","-c","core.quotePath=false"));
        if(repository!=null) { command.add("--git-dir="+repository.toAbsolutePath().normalize()); }
        command.addAll(List.of(arguments));
        var builder=new ProcessBuilder(command);
        builder.environment().keySet().removeIf(key->key.startsWith("GIT_") || key.equals("SSH_ASKPASS"));
        builder.environment().put("GIT_CONFIG_NOSYSTEM","1");
        builder.environment().put("GIT_CONFIG_GLOBAL","/dev/null");
        builder.environment().put("GIT_TERMINAL_PROMPT","0");
        builder.environment().put("GIT_AUTHOR_NAME","RvPort");
        builder.environment().put("GIT_AUTHOR_EMAIL","source@rvport.invalid");
        builder.environment().put("GIT_COMMITTER_NAME","RvPort");
        builder.environment().put("GIT_COMMITTER_EMAIL","source@rvport.invalid");
        try {
            Process process=builder.start(); final Process running=process;
            try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            try {
            if (tracking != null) tracking.register.accept(process);
            var output=executor.submit(()->read(running.getInputStream(),maxOutputBytes,running));
            var error=executor.submit(()->read(running.getErrorStream(),16384,running));
            var writer=executor.submit(()->{
                try(var stdin=running.getOutputStream()) { if(input!=null) stdin.write(input); }
                return null;
            });
            if(!process.waitFor(timeout.toMillis(),TimeUnit.MILLISECONDS)) {
                terminate(process); throw failure("SOURCE_GIT_TIMEOUT",null);
            }
            byte[] result=output.get(); error.get(); writer.get();
            if(process.exitValue()!=0) throw failure("SOURCE_GIT_FAILED",null);
            return result;
            } finally {
                if(process.isAlive()) terminate(process);
                if (tracking != null) tracking.check.run();
            }
            }
        } catch(InterruptedException ex) {
            Thread.currentThread().interrupt(); throw failure("SOURCE_GIT_INTERRUPTED",ex);
        } catch(IOException | java.util.concurrent.ExecutionException ex) {
            Throwable cause=ex instanceof java.util.concurrent.ExecutionException?ex.getCause():ex;
            if(cause instanceof IllegalStateException invalid) throw invalid;
            throw failure("SOURCE_GIT_FAILED",cause);
        }
    }

    private static byte[] read(InputStream stream,int limit,Process process) throws IOException {
        try(stream; var output=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[8192]; int count;
            while((count=stream.read(buffer))!=-1) {
                if((long)output.size()+count>limit) {
                    terminate(process);throw failure("SOURCE_GIT_OUTPUT_TOO_LARGE",null);
                }
                output.write(buffer,0,count);
            }
            return output.toByteArray();
        }
    }

    private static IllegalStateException failure(String code,Throwable cause) {
        // stderr 可能含用户文件名、URL 或内部目录，不能成为 API 错误正文。
        return new IllegalStateException(code,cause);
    }

    private static void terminate(Process process) {
        // 先终止继承了管道的子进程，避免超时后读线程仍等待 EOF。
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }
}
