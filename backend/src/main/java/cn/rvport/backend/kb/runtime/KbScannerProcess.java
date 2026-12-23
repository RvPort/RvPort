package cn.rvport.backend.kb.runtime;

import cn.rvport.backend.worker.TaskExecutionContext;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Deadline supervision stays independent of progress persistence and pipe readers. */
final class KbScannerProcess {
    private KbScannerProcess() {}

    static KbScanRuntimeService.ProcessResult run(ProcessBuilder builder, TaskExecutionContext context, int limit)
            throws IOException, InterruptedException {
        var attempt=context.attemptId();
        var live=new KbProgress(attempt);
        var updates=new KbScanUpdates(context,limit);
        try (var scratch=KbScratch.create(KbScratch.ROOT,attempt)) {
            builder.environment().put("KB_SCANNER_PROGRESS_VERSION","1");
            builder.environment().put("KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID",attempt.toString());
            builder.environment().put("KB_SCANNER_SCRATCH_PARENT",scratch.directory.toString());
            Process process=builder.start();
            long started=System.nanoTime();
            var expired=new AtomicBoolean();
            var stdout=new KbDiagnosticOutput(process.getInputStream(),attempt,false,process::isAlive);
            var stderr=new KbDiagnosticOutput(process.getErrorStream(),attempt,true,process::isAlive).progress(live);
            var out=Thread.ofVirtual().start(stdout);
            var err=Thread.ofVirtual().start(stderr);
            var timer=Thread.ofVirtual().start(()->{
                try {
                    long remaining=TimeUnit.SECONDS.toNanos(limit)-(System.nanoTime()-started);
                    if (!process.waitFor(Math.max(0,remaining),TimeUnit.NANOSECONDS)) {
                        expired.set(true);
                        stop(process);
                    }
                } catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); }
            });
            try {
                scratch.started(process);
                context.registerLocalProcess(process,Duration.ofSeconds(5));
                long poll=Math.min(250,limit*25L);
                while (process.isAlive() && !expired.get()) {
                    var event=live.queue.poll(poll,TimeUnit.MILLISECONDS);
                    if (context.isCancellationRequested()) context.throwIfCancellationRequested();
                    updates.update(event,elapsed(started),process.isAlive());
                }
                timer.join();
                long duration=elapsed(started);
                drain(List.of(out,err),stdout,stderr,System.nanoTime()+TimeUnit.SECONDS.toNanos(10));
                KbProgress.Event event;
                while ((event=live.queue.poll())!=null) updates.update(event,duration,false);
                return new KbScanRuntimeService.ProcessResult(process.isAlive()?null:process.exitValue(),
                        stdout.safeLog(),stderr.safeLog(),Duration.ofMillis(duration),expired.get(),stderr.records(),
                        stderr.status(),stdout.truncated()||stderr.truncated(),stdout.incomplete()||stderr.incomplete(),
                        live.last==null?null:live.last.phase().name());
            } finally {
                timer.interrupt();
                if (process.isAlive()) stop(process);
                stdout.abandon();
                stderr.abandon();
                out.interrupt();
                err.interrupt();
            }
        }
    }

    static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
    }

    static void drain(List<Thread> threads, KbDiagnosticOutput stdout, KbDiagnosticOutput stderr, long deadline)
            throws InterruptedException {
        for (Thread thread:threads) {
            long left=deadline-System.nanoTime();
            if (left>0) thread.join(Duration.ofNanos(left));
        }
        if (threads.getFirst().isAlive()) stdout.abandon();
        if (threads.getLast().isAlive()) stderr.abandon();
    }

    static void stop(Process process) {
        var descendants=process.descendants().toList();
        descendants.forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            process.waitFor(5,TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            if (process.isAlive()) {
                process.destroyForcibly();
                try {
                    process.waitFor(1,TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
