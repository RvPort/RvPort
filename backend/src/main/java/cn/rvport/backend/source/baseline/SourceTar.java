package cn.rvport.backend.source.baseline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;

/** 部署与迁移快照共享 tar 语义。链接最后写入，不可作为后续文件的父目录。 */
public final class SourceTar {
    private SourceTar() {}
    public record Counts(int files, long bytes) {}

    public static Counts write(Path root, TarArchiveOutputStream out) throws IOException {
        SourceLinks.check(root);
        out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
        out.setAddPaxHeadersForNonAsciiNames(true);
        var links = new ArrayList<TarArchiveEntry>();
        var policy = new SourceLinks();
        long bytes = 0;
        int count = 0;
        try (var paths = Files.walk(root)) {
            for (var it = paths.iterator(); it.hasNext();) {
                Path file = it.next();
                if (file.equals(root)) continue;
                String name = root.relativize(file).toString();
                ManagedSourceGit.requirePath(name);
                if (Files.isSymbolicLink(file)) {
                    String target = SourceLinks.read(file);
                    policy.add(name,target);
                    var entry = new TarArchiveEntry(name,TarConstants.LF_SYMLINK);
                    entry.setLinkName(target);
                    links.add(entry);
                    continue;
                }
                boolean directory = Files.isDirectory(file,LinkOption.NOFOLLOW_LINKS);
                if (!directory && !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("SOURCE_OBJECT_UNSUPPORTED");
                var entry = new TarArchiveEntry(file, name, LinkOption.NOFOLLOW_LINKS);
                out.putArchiveEntry(entry);
                if (!directory) {
                    try (var in = Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
                        bytes += in.transferTo(out);
                    }
                    count++;
                }
                out.closeArchiveEntry();
            }
        }
        policy.validate();
        for (var link:links) {
            out.putArchiveEntry(link);
            out.closeArchiveEntry();
        }
        return new Counts(count+links.size(),bytes);
    }
}
