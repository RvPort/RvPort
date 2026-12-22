package cn.rvport.backend.kb.runtime;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.task.*;
import cn.rvport.backend.worker.*;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KbScratchTests {
    @TempDir Path tmp;
    final UUID attempt=UUID.randomUUID();
    final TaskRuntimeHandleRepository handles=mock(TaskRuntimeHandleRepository.class);
    final KbScratch.Reaper reaper=new KbScratch.Reaper(handles);

    @Test void cleanupAndQuarantine() throws Exception {
        Path root=tmp.resolve("work");
        reaper.sweep(root);
        var first=KbScratch.create(root,attempt);
        var second=KbScratch.create(root,attempt);
        Path run=Files.createDirectories(first.directory.resolve("kb-scanner-0/run-a"));
        Files.writeString(run.resolve(".owner"),"kb-scanner-scratch-v1");
        Files.writeString(run.resolve("records.sqlite3"),"mock");
        reaper.sweep(root);
        verifyNoInteractions(handles);
        first.close();
        assertThat(first.directory).doesNotExist();
        Path other=Files.writeString(tmp.resolve("outside"),"safe");
        Files.createSymbolicLink(second.directory.resolve("link"),other);
        second.close();
        assertThat(second.directory).exists();
        assertThat(other).hasContent("safe");
        var third=KbScratch.create(root,attempt);
        Files.writeString(third.directory.resolve(".attempt"),"foreign");
        third.close();
        assertThat(third.directory).exists();
        var bad=KbScratch.create(root,attempt);
        Files.createDirectory(bad.directory.resolve("run-b"));
        bad.close();
        assertThat(bad.directory).exists();
        var big=KbScratch.create(root,attempt);
        Files.writeString(big.directory.resolve(".attempt"),"q".repeat(257));
        big.close();
        assertThat(big.directory).exists();
        Path link=Files.createSymbolicLink(tmp.resolve("rootlink"),root);
        assertThatThrownBy(()->KbScratch.create(link,attempt)).isInstanceOf(IOException.class);
        reaper.sweep(link);
        reaper.sweep(root);
    }

    @Test void onlyReclaimReleasedOrphan() throws Exception {
        Path root=tmp.resolve("work");
        var scratch=KbScratch.create(root,attempt);
        Process child=mock(Process.class);
        when(child.pid()).thenReturn(ProcessHandle.current().pid());
        when(child.isAlive()).thenReturn(true);
        scratch.started(child);
        scratch.close();
        var handle=new TaskRuntimeHandleView(attempt,null,null,null,null,TaskRuntimeHandleStatus.ACTIVE,
                null,null,null,null,null,null,null,null,null,null,null);
        when(handles.findById(attempt)).thenReturn(Optional.of(handle));
        when(handles.findActiveByTaskId(null)).thenReturn(Optional.of(handle),Optional.empty());
        reaper.sweep(root);
        assertThat(scratch.directory).exists();
        reaper.sweep(root);
        assertThat(scratch.directory).exists();
        Files.delete(scratch.directory.resolve(".pid"));
        reaper.sweep(root);
        assertThat(scratch.directory).doesNotExist();
        reaper.sweep(root);
    }

    @Test void persistentIdentityBindsTheMarkerEvenWhenItsContentsAreCopied() throws Exception {
        var root=tmp.resolve("work");
        var held=KbScratch.create(root,attempt);
        Path marker=held.directory.resolve(".attempt");
        assertThat(Files.readString(marker)).isEqualTo("v1 "+held.directory.getFileName()+" "
                +Files.getAttribute(root,"unix:ino")+" "+Files.getAttribute(held.directory,"unix:ino")
                +" "+Files.getAttribute(marker,"unix:ino"));
        var saved=Files.move(marker,tmp.resolve("saved"));
        Files.copy(saved,marker);
        held.close();
        assertThat(marker).exists();
        assertThat(saved).exists();
    }

    @Test void refuseUntrustedRootsAndChangedDirectories() throws Exception {
        var root=tmp.resolve("r");
        var a=KbScratch.create(root,attempt);
        Path moved=Files.move(a.directory,root.resolve("other"));
        Files.createDirectory(a.directory,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        a.close();
        assertThat(a.directory).exists();
        assertThat(moved.resolve(".attempt")).exists();
        var wrong=KbScratch.create(root,attempt);
        Files.writeString(Files.createDirectory(wrong.directory.resolve("run-fake")).resolve(".owner"),"wrong");
        wrong.close();
        assertThat(wrong.directory).exists();
        var wide=KbScratch.create(root,attempt);
        for (int i=0;i<1024;i++) Files.createFile(wide.directory.resolve("item"+i));
        wide.close();
        assertThat(wide.directory.resolve("item0")).exists();
        reaper.sweep(root,-1);
        verifyNoInteractions(handles);
        Files.setPosixFilePermissions(root,java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThatThrownBy(()->KbScratch.create(root,attempt)).isInstanceOf(IOException.class);
        assertThatThrownBy(()->KbScratch.create(tmp.resolve("../"+tmp.getFileName()),attempt)).isInstanceOf(IOException.class);
    }

    @Test void deadlineForInheritedPipesAndLostAttempt() throws Exception {
        var a=new KbDiagnosticOutput(java.io.InputStream.nullInputStream(),attempt,true);
        KbScannerProcess.drain(List.of(Thread.currentThread()),a,a,System.nanoTime()-1);
        assertThat(a.incomplete()).isTrue();
        var context=mock(TaskExecutionContext.class);
        when(context.attemptId()).thenReturn(attempt);
        when(context.isCancellationRequested()).thenReturn(true);
        doThrow(new TaskAttemptLostException()).when(context).throwIfCancellationRequested();
        assertThatThrownBy(()->KbScannerProcess.run(new ProcessBuilder("sleep","10"),context,20))
                .isInstanceOf(TaskAttemptLostException.class);
    }

    @Test void externalFileLocksPreventCleanupUntilReleased() throws Exception {
        Path root=tmp.resolve("work");
        var scratch=KbScratch.create(root,attempt);
        var run=Files.createDirectory(scratch.directory.resolve("run-held"));
        var owner=Files.writeString(run.resolve(".owner"),"kb-scanner-scratch-v1");
        Process holder=lock(owner);
        try {
            scratch.close();
            assertThat(owner).exists();
        } finally {
            holder.destroyForcibly().waitFor();
        }
        holder=lock(scratch.directory.resolve(".attempt"));
        try {
            reaper.sweep(root);
            verifyNoInteractions(handles);
            assertThat(owner).exists();
        } finally {
            holder.destroyForcibly().waitFor();
        }
        var handle=new TaskRuntimeHandleView(attempt,null,null,null,null,TaskRuntimeHandleStatus.TERMINATED,
                null,null,null,null,null,null,null,null,null,null,null);
        when(handles.findById(attempt)).thenReturn(Optional.of(handle));
        Files.writeString(scratch.directory.resolve(".pid"),"2147483647");
        reaper.sweep(root);
        assertThat(scratch.directory).doesNotExist();
    }

    private Process lock(Path marker) throws Exception {
        Process holder=new ProcessBuilder("python3","-c",
                "import sys,time,fcntl; f=open(sys.argv[1],'r+'); fcntl.lockf(f,fcntl.LOCK_EX|fcntl.LOCK_NB); print('locked',flush=True); time.sleep(10)",
                marker.toString()).start();
        assertThat(holder.inputReader().readLine()).isEqualTo("locked");
        return holder;
    }

    @Test void blockedConsumerDoesNotStopDrainOrDeadline() throws Exception {
        var ctx=mock(TaskExecutionContext.class);
        when(ctx.attemptId()).thenReturn(KbProgressTests.ID);
        when(ctx.task()).thenReturn(cn.rvport.backend.testfixture.TestDataFixtures.task());
        doAnswer(call->{
            Process child=call.getArgument(0);
            // 在注册期间阻塞消费者，模拟慢写。子进程只能在持续排空和独立截止均正常时按时退出。
            assertThat(child.waitFor(4,TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(ctx).registerLocalProcess(any(),any());
        String script="import time,sys;print('"+KbProgressTests.SAMPLE.replace("pulse","start")+"',file=sys.stderr,flush=True);"
                +"print('x'*300000,flush=True);print('tail',file=sys.stderr,end='',flush=True);time.sleep(20)";
        var result=KbScannerProcess.run(new ProcessBuilder("python3","-c",script),ctx,1);
        assertThat(result.timedOut()).isTrue();
        assertThat(result.truncated()).isTrue();
        assertThat(result.incomplete()).isTrue();
        verify(ctx).progress(anyInt(),contains("解析源码"),contains("Source parsing"));
        var noisy=KbScannerProcess.run(new ProcessBuilder("python3","-c","import sys; print('x'*20000,file=sys.stderr)"),ctx,5);
        assertThat(noisy.truncated()).isTrue();
        assertThat(noisy.timedOut()).isFalse();
    }

    @Test void stopTree() throws Exception {
        Process child=mock(Process.class);
        ProcessHandle descendant=mock(ProcessHandle.class);
        when(child.descendants()).thenReturn(java.util.stream.Stream.of(descendant));
        when(descendant.isAlive()).thenReturn(true);
        when(child.isAlive()).thenReturn(true);
        KbScannerProcess.stop(child);
        verify(descendant).destroyForcibly();
        verify(child).destroyForcibly();
        when(child.descendants()).thenReturn(java.util.stream.Stream.empty());
        when(child.waitFor(5,TimeUnit.SECONDS)).thenThrow(new InterruptedException());
        KbScannerProcess.stop(child);
        assertThat(Thread.interrupted()).isTrue();
    }

    @Test void deadlineAllowsTermCleanupAndDoesNotConvertItIntoSuccess() throws Exception {
        var context=mock(TaskExecutionContext.class);
        when(context.attemptId()).thenReturn(attempt);
        when(context.task()).thenReturn(cn.rvport.backend.testfixture.TestDataFixtures.task());
        var script="import signal,sys,time; signal.signal(signal.SIGTERM,lambda *_: (time.sleep(0.4),sys.exit(0))); time.sleep(15)";
        var result=KbScannerProcess.run(new ProcessBuilder("python3","-c",script),context,2);
        assertThat(result.timedOut()).isTrue();
        assertThat(result.exitCode()).isZero();
        assertThat(result.duration().toMillis()).isGreaterThanOrEqualTo(2000);
        verify(context).log(eq(TaskLogType.STDERR),contains("Waiting for scanner"));
    }

    @Test void deadlineAndNormalExit() throws Exception {
        var context=mock(TaskExecutionContext.class);
        when(context.attemptId()).thenReturn(KbProgressTests.ID);
        when(context.task()).thenReturn(cn.rvport.backend.testfixture.TestDataFixtures.task());
        var result=KbScannerProcess.run(new ProcessBuilder("python3","-c",
                "import sys,time; print('"+KbProgressTests.SAMPLE+"',file=sys.stderr,flush=True); time.sleep(10)"),context,1);
        assertThat(result.timedOut()).isTrue();
        assertThat(result.lastStage()).isEqualTo("frontend");
        verify(context).log(eq(TaskLogType.STDERR),contains("Deadline in"));
        var old=KbScannerProcess.run(new ProcessBuilder("python3","-c","print('legacy')"),context,5);
        assertThat(old.lastStage()).isNull();
        assertThat(old.timedOut()).isFalse();
        assertThat(old.exitCode()).isZero();
    }
}
