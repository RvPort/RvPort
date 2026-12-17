package cn.rvport.backend.source.submodule;

import java.io.IOException;
import java.nio.file.*;
import java.util.Comparator;

/** 只接受调用方持有的候选目录；不追踪符号链接，不扫描其他历史数据。 */
public final class ImportFiles {
    private ImportFiles() { }
    public static void discard(Path directory) {
        if (directory == null || !Files.exists(directory,LinkOption.NOFOLLOW_LINKS)) return;
        try(var paths=Files.walk(directory)) {
            for(Path path:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch(IOException ignored) {
            // 清理失败不覆盖发布/取消的主要结果，剩余空间仍是未发布候选。
        }
    }
}
