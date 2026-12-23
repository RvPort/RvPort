package cn.rvport.backend.kb.runtime;

import cn.rvport.backend.task.TaskRuntimeHandleRepository;
import java.io.IOException;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Private per-attempt roots only. Never trust a path from the child or source tree. */
final class KbScratch implements AutoCloseable {
    private static final Set<PosixFilePermission> MODE = PosixFilePermissions.fromString("rwx------");
    static final Path ROOT = Path.of(System.getProperty("java.io.tmpdir"),"rvport-kb-attempts");
    final Path directory;
    private final FileChannel claim;
    private final Object identity;
    private Process child;

    static KbScratch create(Path root, UUID attempt) throws IOException {
        try { Files.createDirectory(root, PosixFilePermissions.asFileAttribute(MODE)); }
        catch (FileAlreadyExistsException exists) { /* verify below */ }
        verify(root);
        Path dir=Files.createTempDirectory(root,attempt+"_",PosixFilePermissions.asFileAttribute(MODE));
        return new KbScratch(dir);
    }

    private static Object verify(Path path) throws IOException {
        var attr=Files.readAttributes(path,PosixFileAttributes.class,NOFOLLOW_LINKS);
        if (!attr.isDirectory() || !attr.permissions().equals(MODE) || !path.toRealPath().equals(path)
                || !attr.owner().getName().equals(System.getProperty("user.name")))
            throw new IOException("KB_SCRATCH_UNSAFE");
        return Objects.requireNonNull(attr.fileKey());
    }

    private KbScratch(Path dir) throws IOException {
        directory=dir;
        identity=verify(dir);
        Path marker=dir.resolve(".attempt");
        Files.createFile(marker, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(marker,stamp(dir),WRITE,NOFOLLOW_LINKS);
        claim=FileChannel.open(marker,WRITE,NOFOLLOW_LINKS);
        claim.lock();
    }

    // Docker 重启可能改变 overlay 挂载的设备号。仅在本次挂载内比较设备号，
    // 持久标记绑定私有根、随机执行目录和标记文件三个 inode。
    private static String stamp(Path dir) throws IOException {
        Path root=dir.getParent();
        verify(root);
        Path marker=dir.resolve(".attempt");
        Object device=Files.getAttribute(root,"unix:dev",NOFOLLOW_LINKS);
        if (!device.equals(Files.getAttribute(dir,"unix:dev",NOFOLLOW_LINKS))
                || !device.equals(Files.getAttribute(marker,"unix:dev",NOFOLLOW_LINKS)))
            throw new IOException("KB_SCRATCH_MOUNT");
        return "v1 "+dir.getFileName()+" "+Files.getAttribute(root,"unix:ino",NOFOLLOW_LINKS)
                +" "+Files.getAttribute(dir,"unix:ino",NOFOLLOW_LINKS)
                +" "+Files.getAttribute(marker,"unix:ino",NOFOLLOW_LINKS);
    }

    void started(Process process) throws IOException {
        child=process;
        Files.writeString(directory.resolve(".pid"),Long.toString(child.pid()),CREATE_NEW);
    }

    @Override public void close() {
        try (claim) {
            if (child==null || !child.isAlive()) remove(directory,identity);
        } catch (IOException | RuntimeException unsafe) { warn(); }
    }

    private static void warn() {
        LoggerFactory.getLogger(KbScratch.class).warn("KB_SCRATCH_RETAINED 扫描临时目录待回收 / Scan scratch retained");
    }

    static void recover(Path dir, TaskRuntimeHandleRepository handles) throws IOException {
        UUID attempt=UUID.fromString(dir.getFileName().toString().split("_",2)[0]);
        Object key=verify(dir);
        // Closing the channel releases its file lock, including on validation failures.
        try (var file=FileChannel.open(dir.resolve(".attempt"),WRITE,NOFOLLOW_LINKS)) {
            if (file.tryLock()==null) return;
            var handle=handles.findById(attempt).orElseThrow();
            if (handles.findActiveByTaskId(handle.taskId()).filter(h->h.id().equals(attempt)).isPresent()) return;
            Path pid=dir.resolve(".pid");
            if (Files.exists(pid,NOFOLLOW_LINKS)
                    && ProcessHandle.of(Long.parseLong(read(pid))).isPresent()) return;
            remove(dir,key);
        } catch (OverlappingFileLockException active) { /* this worker owns it */ }
    }

    private static String read(Path file) throws IOException {
        if (!Files.isRegularFile(file,NOFOLLOW_LINKS) || Files.size(file)>256)
            throw new IOException("KB_SCRATCH_MARKER");
        return Files.readString(file);
    }

    private static void remove(Path dir, Object identity) throws IOException {
        if (!identity.equals(verify(dir)) || !read(dir.resolve(".attempt")).equals(stamp(dir)))
            throw new IOException("KB_SCRATCH_IDENTITY");
        // Never follow symlinks. A managed directory contains at most one scanner run.
        try (var paths=Files.walk(dir,4)) {
            var items=paths.limit(1025).toList();
            if (items.size()>1024) throw new IOException("KB_SCRATCH_SIZE");
            for (Path path:items) {
                if (Files.isSymbolicLink(path)) throw new IOException("KB_SCRATCH_LINK");
                if (!path.equals(dir) && Files.isDirectory(path,NOFOLLOW_LINKS)
                        && path.getFileName().toString().startsWith("run-")) {
                    Path owner=path.resolve(".owner");
                    if (!read(owner).equals("kb-scanner-scratch-v1")) throw new IOException("KB_SCRATCH_OWNER");
                    try (var channel=FileChannel.open(owner,WRITE,NOFOLLOW_LINKS); var lock=channel.tryLock()) {
                        if (lock==null) throw new IOException("KB_SCRATCH_BUSY");
                    }
                }
            }
            if (!identity.equals(verify(dir))) throw new IOException("KB_SCRATCH_CHANGED");
            for (Path file:items.reversed()) {
                if (!file.equals(dir) && !file.equals(dir.resolve(".attempt"))) Files.delete(file);
            }
        }
        Files.delete(dir.resolve(".attempt"));
        Files.delete(dir);
    }

    @Component
    @ConditionalOnProperty(prefix="rvport.worker",name="enabled",havingValue="true")
    static class Reaper {
        private final TaskRuntimeHandleRepository handles;
        Reaper(TaskRuntimeHandleRepository handles) { this.handles=handles; }

        @Scheduled(initialDelay=0,fixedDelay=300000)
        void sweep() { sweep(ROOT); }

        void sweep(Path root) { sweep(root, 2_000_000_000L); }

        void sweep(Path root, long budgetNanos) {
            if (!Files.exists(root, NOFOLLOW_LINKS)) return;
            try {
                verify(root);
                long start=System.nanoTime();
                try (var dirs=Files.list(root)) {
                    for (Path dir:dirs.limit(64).toList()) {
                        if (System.nanoTime()-start>budgetNanos) break;
                        try { recover(dir,handles); }
                        catch (IOException | RuntimeException unsafe) { warn(); }
                    }
                }
            } catch (IOException | RuntimeException unsafe) { warn(); }
        }
    }
}
