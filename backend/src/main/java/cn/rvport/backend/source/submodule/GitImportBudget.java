package cn.rvport.backend.source.submodule;

import cn.rvport.backend.worker.TaskExecutionContext;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** 单次导入共享截止时间与磁盘预算，包含网络进程及其后代。 */
public final class GitImportBudget implements AutoCloseable {
    private final Path root;
    private final long maxBytes;
    private final Instant deadline;
    private final TaskExecutionContext context;
    private final java.util.Set<Process> processes = ConcurrentHashMap.newKeySet();
    private final AtomicReference<RuntimeException> failure = new AtomicReference<>();
    private final ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    private final AutoCloseable tracking;

    public GitImportBudget(Path root, long maxBytes, Instant deadline, TaskExecutionContext context) {
        this.root=root; this.maxBytes=maxBytes; this.deadline=deadline; this.context=context;
        tracking=cn.rvport.backend.source.baseline.ManagedGitProcess.track(this::register,this::check);
        monitor.scheduleWithFixedDelay(this::inspect, 0, 200, TimeUnit.MILLISECONDS);
    }
    public void register(Process process) {
        processes.add(process);
        try { if (context!=null) context.registerLocalProcess(process, Duration.ofSeconds(2)); check(); }
        catch(RuntimeException ex) { terminate(process); throw ex; }
    }
    public void check() {
        if (context!=null) context.throwIfCancellationRequested();
        checkLimits();
    }
    private void checkLimits() {
        RuntimeException ex=failure.get(); if(ex!=null) throw ex;
        if(!Instant.now().isBefore(deadline)) throw limit("TOTAL_TIME").limit(Instant.now().toEpochMilli(),deadline.toEpochMilli());
    }
    void inspect() {
        try {
            // 巡检只读取本地取消标志；真实 attempt 围栏由执行线程的 check/register/publish 校验。
            // 避免停止巡检时中断数据库事务，也不为每次磁盘采样创建数据库事务。
            if(context!=null && context.isCancellationRequested()) throw new cn.rvport.backend.worker.TaskCancelledException("任务已取消");
            checkLimits();
            Files.walkFileTree(root,new CacheVisitor(maxBytes));
            processes.removeIf(p -> !p.isAlive());
        } catch(IOException | java.io.UncheckedIOException ex) {
            fail(new SubmoduleFailure("SOURCE_SUBMODULE_FETCH_FAILED","SUBMODULE_FETCH","",null,"CACHE_UNREADABLE",false));
        } catch(RuntimeException ex) { fail(ex); }
    }
    private void fail(RuntimeException ex) {failure.compareAndSet(null,ex);processes.forEach(GitImportBudget::terminate);}
    static final class CacheVisitor extends SimpleFileVisitor<Path> {
        private final long maximum;
        private long size;
        CacheVisitor(long maximum) {this.maximum=maximum;}
        @Override public FileVisitResult visitFile(Path file,java.nio.file.attribute.BasicFileAttributes attributes) {
            if(attributes.isRegularFile()) {
                size+=attributes.size();
                if(size>maximum) throw limit("CACHE_BYTES").limit(size,maximum);
            }
            return FileVisitResult.CONTINUE;
        }
        @Override public FileVisitResult visitFileFailed(Path file,IOException failure)throws IOException {
            // Git 会原子替换 lock/pack 文件；已消失路径没有占用缓存，其他读取错误仍须失败。
            if(failure instanceof NoSuchFileException)return FileVisitResult.CONTINUE;
            throw failure;
        }
    }
    private static SubmoduleFailure limit(String reason) {
        return new SubmoduleFailure("SOURCE_SUBMODULE_LIMIT_EXCEEDED","SUBMODULE_FETCH","",null,reason,false);
    }
    private static void terminate(Process process) {process.descendants().forEach(ProcessHandle::destroyForcibly);if(process.isAlive())process.destroyForcibly();}
    @Override public void close() {
        monitor.shutdown();processes.forEach(GitImportBudget::terminate);
        try { tracking.close(); } catch(Exception impossible) { throw new IllegalStateException(impossible); }
    }
}
