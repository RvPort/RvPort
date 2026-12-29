package cn.rvport.backend.ai.migration.executor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 执行器容器生命周期：一次性 docker run（--rm）+ 取消 kill + 超时 + 同名孤儿清理。
 *
 * <p>直接驱动 docker CLI 进程（supervisor 模式不适用：docker run 本身就是生命周期管理器，
 * kill 容器用独立 docker kill 调用）。输出上限与任务日志脱敏由调用方负责。
 */
@Service
public class ExecutorContainerService {

    private static final Logger log = LoggerFactory.getLogger(ExecutorContainerService.class);
    private static final int OUTPUT_LIMIT_CHARS = 64 * 1024;
    /** stdout 缓冲上限：pi --mode json 事件流随任务时长/用例数线性增长（实测 4 分钟 ~311KB，
     *  几小时的大项目验证可达几十 MB），128M 字符（≈256MB 堆）覆盖 7-8 小时验证并留余量；
     *  worker JVM 堆 -Xmx16g 下安全。截断后判读以 verify_result.json 结论文件为准（判定层不受影响）。 */
    private static final int STDOUT_SINK_LIMIT_CHARS = 128 * 1024 * 1024;

    private final ExecutorContainerProperties properties;
    private final DockerCli cli;

    @org.springframework.beans.factory.annotation.Autowired
    public ExecutorContainerService(AiMigrationExecutorProperties executorProperties, ExecutorIsolationProperties isolation) {
        this(new ExecutorContainerProperties(executorProperties.image(), executorProperties.dockerTimeout(), isolation),
                new ProcessDockerCli());
    }

    ExecutorContainerService(ExecutorContainerProperties properties) {
        this(properties, new ProcessDockerCli());
    }

    ExecutorContainerService(ExecutorContainerProperties properties, DockerCli cli) {
        this.properties = properties;
        this.cli = cli;
    }

    /** 单次执行：清理同名残留 → 启动 → 等待（超时/取消）→ 返回退出码与输出。 */
    public ExecutorContainerResult execute(
            UUID taskId,
            Path workspace,
            Map<String, String> environment,
            CancellationToken cancellation) throws IOException, InterruptedException {
        return execute(taskId, workspace, workspace, environment, cancellation);
    }

    /** 同上，hostWorkspace 为 docker daemon 可见的宿主路径（worker 自身运行在容器内时必传）。 */
    public ExecutorContainerResult execute(
            UUID taskId,
            Path workspace,
            Path hostWorkspace,
            Map<String, String> environment,
            CancellationToken cancellation) throws IOException, InterruptedException {
        return execute(taskId, workspace, hostWorkspace, environment, cancellation, null);
    }

    /**
     * 同上，并把"终止本次执行器容器"登记为任务的可取消资源。
     *
     * <p>用户取消任务时，任务框架先对各可取消资源调用 cancel，再中断 worker 线程；只中断线程
     * 不会结束 docker run 子进程，容器会带着模型密钥继续运行。register 为 null 时不登记（测试/一次性调用）。
     */
    public ExecutorContainerResult execute(
            UUID taskId,
            Path workspace,
            Path hostWorkspace,
            Map<String, String> environment,
            CancellationToken cancellation,
            java.util.function.Consumer<Runnable> registerCancellation) throws IOException, InterruptedException {
        return executeAttempt(taskId,workspace,hostWorkspace,environment,cancellation,registerCancellation,taskId,null,null,null);
    }

    /** 真实 Worker 必须传领取 attempt，避免迟到取消杀掉同任务的新执行器。 */
    public ExecutorContainerResult executeAttempt(UUID taskId,Path workspace,Path hostWorkspace,Map<String,String> environment,
            CancellationToken cancellation,java.util.function.Consumer<Runnable> registerCancellation,UUID attemptId)
            throws IOException,InterruptedException {
        return executeAttempt(taskId,workspace,hostWorkspace,environment,cancellation,registerCancellation,attemptId,null,null,null);
    }

    /**
     * 同上，并把执行器全量输出逐行落盘到 {@code executorLogPath}（方案②：日志持久化到运行仓库）。
     * 日志写入失败不中断执行主流程（仅放弃落盘）；{@code executorLogPath} 为 null 时保持原语义。
     */
    public ExecutorContainerResult executeAttempt(UUID taskId,Path workspace,Path hostWorkspace,Map<String,String> environment,
            CancellationToken cancellation,java.util.function.Consumer<Runnable> registerCancellation,UUID attemptId,
            java.nio.file.Path executorLogPath)
            throws IOException,InterruptedException {
        return executeAttempt(taskId,workspace,hostWorkspace,environment,cancellation,registerCancellation,attemptId,executorLogPath,null,null);
    }

    /**
     * 同上，并在进程存活期间把每一行输出（带 [STDOUT]/[STDERR] 前缀）实时交给
     * {@code lineSink}（方案③：迁移过程任务页三窗口实时跟随）。lineSink 为 null 时保持原语义。
     */
    public ExecutorContainerResult executeAttempt(UUID taskId,Path workspace,Path hostWorkspace,Map<String,String> environment,
            CancellationToken cancellation,java.util.function.Consumer<Runnable> registerCancellation,UUID attemptId,
            java.nio.file.Path executorLogPath,java.util.function.Consumer<String> lineSink)
            throws IOException,InterruptedException {
        // 迁移调用点：outputHostPath=null 保持 workspace/output 默认挂载
        return executeAttempt(taskId,workspace,hostWorkspace,environment,cancellation,registerCancellation,attemptId,
                executorLogPath,lineSink,null);
    }

    /**
     * 同上，并允许覆盖 /app/output 的 bind 源（{@code outputHostPath}，docker daemon 可见宿主路径）。
     * 构建验证传 output/verify 子目录把容器输出与迁移产物隔离；null 时挂 workspace/output
     * （迁移语义零变化）。
     */
    public ExecutorContainerResult executeAttempt(UUID taskId,Path workspace,Path hostWorkspace,Map<String,String> environment,
            CancellationToken cancellation,java.util.function.Consumer<Runnable> registerCancellation,UUID attemptId,
            java.nio.file.Path executorLogPath,java.util.function.Consumer<String> lineSink,
            java.nio.file.Path outputHostPath)
            throws IOException,InterruptedException {
        return executeAttempt(taskId,workspace,hostWorkspace,environment,cancellation,registerCancellation,attemptId,
                executorLogPath,lineSink,outputHostPath,null);
    }

    /**
     * 同上，并允许覆盖 /app/input 的 bind 源（{@code inputHostPath}，docker daemon 可见宿主路径）。
     * 构建验证传合成输入目录（迁移后状态 scan_result 副本，修订 1 补遗）；null 时挂 workspace/input
     * （迁移语义零变化）。
     */
    public ExecutorContainerResult executeAttempt(UUID taskId,Path workspace,Path hostWorkspace,Map<String,String> environment,
            CancellationToken cancellation,java.util.function.Consumer<Runnable> registerCancellation,UUID attemptId,
            java.nio.file.Path executorLogPath,java.util.function.Consumer<String> lineSink,
            java.nio.file.Path outputHostPath,java.nio.file.Path inputHostPath)
            throws IOException,InterruptedException {
        return executeAttempt(taskId,workspace,hostWorkspace,environment,cancellation,registerCancellation,
                attemptId,executorLogPath,lineSink,outputHostPath,inputHostPath,false);
    }

    public ExecutorContainerResult executeAttempt(UUID taskId,Path workspace,Path hostWorkspace,Map<String,String> environment,
            CancellationToken cancellation,java.util.function.Consumer<Runnable> registerCancellation,UUID attemptId,
            java.nio.file.Path executorLogPath,java.util.function.Consumer<String> lineSink,
            Path outputHostPath,Path inputHostPath,boolean reportReview) throws IOException,InterruptedException {
        java.util.Objects.requireNonNull(attemptId,"AI_MIGRATION_ATTEMPT_REQUIRED");
        String containerName = ExecutorContainerCommandFactory.containerName(taskId)+(attemptId.equals(taskId)?"":"-"+attemptId);
        // 重试场景的孤儿容器：--rm 容器异常残留（如 daemon 重启窗口）时先移除。
        if(cli.ownsContainer(containerName))cli.runQuiet(ExecutorContainerCommandFactory.removeCommand(containerName));

        java.io.BufferedWriter executorLog = openExecutorLog(executorLogPath);
        try {
            return executeAttempt(taskId,workspace,hostWorkspace,environment,cancellation,registerCancellation,
                    attemptId,containerName,executorLog,lineSink,outputHostPath,inputHostPath,reportReview);
        } finally {
            if(executorLog!=null)try{executorLog.close();}catch(IOException closeFailure){log.debug("executor log close failed",closeFailure);}
        }
    }

    private ExecutorContainerResult executeAttempt(UUID taskId,Path workspace,Path hostWorkspace,Map<String,String> environment,
            CancellationToken cancellation,java.util.function.Consumer<Runnable> registerCancellation,UUID attemptId,
            String containerName,java.io.BufferedWriter executorLog,java.util.function.Consumer<String> lineSink,
            java.nio.file.Path outputHostPath,java.nio.file.Path inputHostPath,boolean reportReview)
            throws IOException,InterruptedException {
        if(cli.ownsContainer(containerName))cli.runQuiet(ExecutorContainerCommandFactory.removeCommand(containerName));

        List<String> command = ExecutorContainerCommandFactory.runCommand(
                properties.image(), containerName, workspace, hostWorkspace, environment, Map.of(),
                properties.isolation(), outputHostPath, inputHostPath, reportReview);
        log.info("executor container starting name={} image={}", containerName, properties.image());
        if(executorLog!=null)writeExecutorLog(executorLog,"[executor] container="+containerName+" image="+properties.image());

        DockerCli.ProcessHandle process = lineSink == null ? cli.start(command) : cli.start(command, lineSink);
        AtomicBoolean killed = new AtomicBoolean(false);
        Runnable killOnce = () -> {
            if (killed.compareAndSet(false, true)) {
                process.abort();
                if(cli.ownsContainer(containerName))cli.runQuiet(ExecutorContainerCommandFactory.killCommand(containerName));
                log.info("executor container killed name={}", containerName);
            }
        };
        if (registerCancellation != null) {
            // 登记失败（任务已失去归属）时 execute 会抛出；此时容器刚启动，必须先终止它。
            try {
                registerCancellation.accept(killOnce);
            } catch (RuntimeException registrationFailed) {
                killOnce.run();
                throw registrationFailed;
            }
        }
        Thread killer = null;
        if (cancellation != null) {
            killer = new Thread(() -> {
                try {
                    cancellation.await();
                    killOnce.run();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }, "executor-cancel-" + taskId);
            killer.setDaemon(true);
            killer.start();
        }
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        boolean timedOut;
        try {
            timedOut = !process.waitFor(properties.dockerTimeout(), stdout, stderr);
            if (timedOut) {
                killOnce.run();
                log.warn("executor container timed out name={} timeout={}s", containerName,
                        properties.dockerTimeout().toSeconds());
            }
            // 全量流落盘（方案②）：StringBuilder 内为未截断的完整输出；逐行带流前缀写入 executor.log
            if (executorLog != null) {
                stdout.toString().lines().forEach(line -> writeExecutorLog(executorLog, "[STDOUT] " + line));
                stderr.toString().lines().forEach(line -> writeExecutorLog(executorLog, "[STDERR] " + line));
            }
        } catch(IOException|InterruptedException|RuntimeException failure) {
            killOnce.run();throw failure;
        } finally {
            if (killer != null) {
                killer.interrupt();
            }
        }
        String out = clip(stdout.toString());
        String err = clip(stderr.toString());
        int exitCode = timedOut ? -1 : process.exitValue();
        log.info("executor container finished name={} exit={} timedOut={}", containerName, exitCode, timedOut);
        if(executorLog!=null)writeExecutorLog(executorLog,"[executor] finished exit="+exitCode+" timedOut="+timedOut
                +" stdoutChars="+stdout.length()+" stderrChars="+stderr.length());
        return new ExecutorContainerResult(exitCode, timedOut, out, err, merge(out, err));
    }

    /** 打开执行器日志文件（父目录自动创建）；打开失败返回 null（落盘失败不中断执行）。 */
    private java.io.BufferedWriter openExecutorLog(java.nio.file.Path executorLogPath) {
        if (executorLogPath == null) return null;
        try {
            java.nio.file.Files.createDirectories(executorLogPath.toAbsolutePath().getParent());
            return java.nio.file.Files.newBufferedWriter(executorLogPath.toAbsolutePath(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException openFailure) {
            log.warn("executor log open failed path={} reason={}", executorLogPath, openFailure.toString());
            return null;
        }
    }

    /** 追加一行执行器日志；写入失败仅告警（落盘尽力而为，不中断执行）。 */
    private void writeExecutorLog(java.io.BufferedWriter executorLog, String line) {
        try {
            executorLog.write(line);
            executorLog.newLine();
            executorLog.flush();
        } catch (IOException writeFailure) {
            log.warn("executor log write failed reason={}", writeFailure.toString());
        }
    }

    /** 调用方传入的均为 StringBuilder#toString()，不为 null；超长输出截断到上限，防止刷屏撑爆任务日志。 */
    private static String clip(String text) {
        return text.length() <= OUTPUT_LIMIT_CHARS ? text : text.substring(0, OUTPUT_LIMIT_CHARS);
    }

    private static String merge(String out, String err) {
        if (out.isBlank()) {
            return err;
        }
        if (err.isBlank()) {
            return out;
        }
        return out + "\n" + err;
    }

    /** 取消信号：await 阻塞直到取消或线程被中断（超时路径由 waitFor 兜底）。 */
    public interface CancellationToken {
        void await() throws InterruptedException;

        /**
         * 表示"本次执行不提供取消信号"。await 必须一直阻塞到线程被中断：
         * 若立即返回，killer 线程会在 docker run 启动后立刻下发 docker kill（与容器创建竞态），
         * 并把 killed 置为 true，使随后真正的超时 kill 被跳过。
         */
        static CancellationToken none() {
            return () -> {
                final Object gate = new Object();
                // 循环只为吸收 wait 的虚假唤醒；唯一正常出口是被 interrupt（抛 InterruptedException）。
                synchronized (gate) {
                    while (true) {
                        gate.wait();
                    }
                }
            };
        }
    }

    /** docker CLI 抽象（生产=进程，测试=stub）。 */
    interface DockerCli {
        ProcessHandle start(java.util.List<String> command) throws IOException;

        /**
         * 同上，并在进程存活期间把 stdout/stderr 的每一行（带 [STDOUT]/[STDERR] 前缀）
         * 实时交给 {@code lineSink}（方案③：迁移过程三窗口实时跟随）。lineSink 为 null 时等价于 start。
         */
        default ProcessHandle start(java.util.List<String> command, java.util.function.Consumer<String> lineSink) throws IOException {
            return start(command);
        }

        void runQuiet(java.util.List<String> command);

        default boolean ownsContainer(String name) {return false;}

        default List<String> ownedNames(String network) throws IOException,InterruptedException {return List.of();}

        interface ProcessHandle {
            default void abort() { }
            boolean waitFor(Duration timeout, StringBuilder stdout, StringBuilder stderr)
                    throws IOException, InterruptedException;

            int exitValue();
        }
    }

    static final class ProcessDockerCli implements DockerCli {
        @FunctionalInterface interface Inspector { Process start(String name) throws IOException; }
        private final Inspector inspector;
        ProcessDockerCli() {
            this(name -> new ProcessBuilder("docker","inspect","--format",
                    "{{index .Config.Labels \"rvport.role\"}}|{{index .Config.Labels \"rvport.executor.name\"}}",name)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start());
        }
        ProcessDockerCli(Inspector inspector) { this.inspector=inspector; }
        @Override public List<String> ownedNames(String network)throws IOException,InterruptedException {
            var handle=start(List.of("docker","ps","-a","--filter","label=rvport.role=ai-executor",
                    "--filter","label=rvport.executor.network="+network,"--format","{{.Names}}"));
            StringBuilder out=new StringBuilder();
            try {
                if(!handle.waitFor(Duration.ofSeconds(5),out,new StringBuilder()) || handle.exitValue()!=0)return List.of();
                return out.toString().lines().filter(name->!name.isBlank()).limit(1000).toList();
            } finally {handle.abort();}
        }
        @Override public boolean ownsContainer(String name) {
            if(!name.matches("rvport-executor-[0-9a-f-]{36,73}"))return false;
            try {
                var process=inspector.start(name);
                try {
                    if(!process.waitFor(5,TimeUnit.SECONDS))return false;
                    byte[] bytes=process.getInputStream().readNBytes(1024);
                    return process.exitValue()==0 && ("ai-executor|"+name).equals(new String(bytes,StandardCharsets.UTF_8).trim());
                } finally {if(process.isAlive())process.destroyForcibly();}
            } catch(IOException ex) {return false;}
            catch(InterruptedException ex) {Thread.currentThread().interrupt();return false;}
        }
        @Override
        public ProcessHandle start(java.util.List<String> command) throws IOException {
            return start(command, null);
        }

        @Override
        public ProcessHandle start(java.util.List<String> command, java.util.function.Consumer<String> lineSink) throws IOException {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(false);
            Process process = builder.start();
            StringBuilder stdout = new StringBuilder();
            StringBuilder stderr = new StringBuilder();
            Thread outReader = reader(process.getInputStream(), stdout, "[STDOUT] ", lineSink);
            Thread errReader = reader(process.getErrorStream(), stderr, "[STDERR] ", lineSink);
            return new ProcessHandle() {
                @Override public void abort() {
                    process.descendants().forEach(java.lang.ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
                @Override
                public boolean waitFor(Duration timeout, StringBuilder out, StringBuilder err2)
                        throws IOException, InterruptedException {
                    boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
                    try {
                        outReader.join(2000);
                        errReader.join(2000);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    out.append(stdout);
                    err2.append(stderr);
                    return finished;
                }

                @Override
                public int exitValue() {
                    return process.exitValue();
                }
            };
        }

        @Override
        public void runQuiet(List<String> command) {
            try {
                ProcessBuilder builder = new ProcessBuilder(command);
                builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                builder.redirectError(ProcessBuilder.Redirect.DISCARD);
                Process process = builder.start();
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (Exception ex) {
                log.debug("docker quiet command failed (tolerated): {}", command, ex);
            }
        }

        /**
         * 逐 chunk 读取进程流并追加到 sink；带 lineSink 时按行拆分实时回调（保留半行
         * 状态跨 chunk，流结束时若残余无换行也回调一次）。回调异常按失败流处理：仅告警，
         * 不中断读取（实时跟随是尽力而为，主职责仍是收集完整输出）。
         */
        private static void emitLine(java.util.function.Consumer<String> lineSink, String line) {
            try {
                lineSink.accept(line);
            } catch (RuntimeException sinkFailure) {
                log.debug("executor line sink rejected line (tolerated): {}", sinkFailure.toString());
            }
        }

        private static Thread reader(java.io.InputStream stream, StringBuilder sink, String prefix,
                java.util.function.Consumer<String> lineSink) {
            Thread thread = new Thread(() -> {
                try (var reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    char[] chunk=new char[8192];int count;
                    StringBuilder pending = new StringBuilder();
                    while ((count = reader.read(chunk)) != -1) {
                        String text = new String(chunk, 0, count);
                        synchronized (sink) {
                            if (sink.length() < STDOUT_SINK_LIMIT_CHARS) {
                                sink.append(text,0,Math.min(text.length(),STDOUT_SINK_LIMIT_CHARS-sink.length()));
                            }
                        }
                        if (lineSink != null) {
                            pending.append(text);
                            int newlineIndex;
                            while ((newlineIndex = pending.indexOf("\n")) >= 0) {
                                String line = pending.substring(0, newlineIndex);
                                pending.delete(0, newlineIndex + 1);
                                if (!line.isBlank()) emitLine(lineSink, prefix + line);
                            }
                            // 流结束时的残余（无换行结尾）在 read 循环外统一 flush
                        }
                    }
                    if (lineSink != null && pending.length() > 0 && !pending.toString().isBlank()) {
                        emitLine(lineSink, prefix + pending);
                    }
                } catch (IOException ignored) {
                    // 进程终止时流关闭属正常路径
                }
            });
            thread.setDaemon(true);
            thread.start();
            return thread;
        }
    }
}
