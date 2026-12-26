package cn.rvport.backend.source.baseline;

import cn.rvport.backend.common.error.ApiException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;

/** 链接只作为树中的叶节点。按逻辑目录解析目标，不访问目标所在的主机文件系统。 */
public final class SourceLinks {
    public static final String MODE = "120000";
    static final int MAX_TARGET = 4095;
    private final Map<String,String> targets = new HashMap<>();
    private final Map<String,Path> resolved = new HashMap<>();
    private final Set<String> active = new HashSet<>();
    private final Map<String,Integer> depths = new HashMap<>();
    private int remaining;

    public SourceLinks() { this(4_000_000); }
    SourceLinks(int budget) { remaining = budget; }

    public void add(String path, String value) {
        ManagedSourceGit.requirePath(path);
        if (value.isEmpty() || value.indexOf('\0') >= 0 || value.getBytes(StandardCharsets.UTF_8).length > MAX_TARGET)
            throw invalid(path, "SYMLINK_TARGET_INVALID");
        if (value.startsWith("/") || value.contains("\\") || value.matches("(?s)^[a-zA-Z]:.*"))
            throw invalid(path, "SYMLINK_OUTSIDE_PROJECT");
        targets.put(path, value);
        resolved.clear();
        depths.clear();
    }

    public void validate() {
        for (String path : targets.keySet()) resolve(path);
    }

    // null 表示在项目内部遇到不可解引用的环。仅缓存完成解析的节点。
    private Path resolve(String path) {
        if (resolved.containsKey(path)) return resolved.get(path);
        if (!active.add(path)) return null;
        try {
            if (active.size() > 256) throw invalid(path, "SYMLINK_RESOLUTION_LIMIT");
            Path base = Path.of("/").resolve(path).getParent();
            boolean cyclic = false;
            int depth = 1;
            for (String part : targets.get(path).split("/")) {
                if (--remaining < 0) throw invalid(path, "SYMLINK_RESOLUTION_LIMIT");
                if (part.isEmpty() || part.equals(".")) continue;
                if (part.equals("..")) {
                    base = base.getParent();
                    if (base == null) throw invalid(path, "SYMLINK_OUTSIDE_PROJECT");
                    continue;
                }
                if (part.equalsIgnoreCase(".git")) throw invalid(path, "SYMLINK_GIT_METADATA");
                base = base.resolve(part);
                if (base.toString().length() > MAX_TARGET) throw invalid(path, "SYMLINK_RESOLUTION_LIMIT");
                String candidate = base.toString().substring(1);
                if (targets.containsKey(candidate)) {
                    Path target = resolve(candidate);
                    if (target == null) {
                        // 环本身不解引用，仍按缺失分量审查后缀，禁止借此隐藏越界或元数据路径。
                        cyclic = true;
                    } else {
                        depth = Math.max(depth, 1 + depths.get(candidate));
                        if (depth > 256) throw invalid(path, "SYMLINK_RESOLUTION_LIMIT");
                        base = target;
                    }
                }
            }
            if (cyclic) base = null;
            depths.put(path, depth);
            resolved.put(path, base);
            return base;
        } finally {
            active.remove(path);
        }
    }

    public static void check(Path root) throws IOException {
        if (!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)) throw invalid(".", "SYMLINK_ROOT_INVALID");
        var links = new SourceLinks();
        try (var paths = Files.walk(root)) {
            for (var it = paths.iterator(); it.hasNext();) {
                Path path = it.next();
                if (Files.isSymbolicLink(path)) links.add(root.relativize(path).toString(), read(path));
                else if (!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("SOURCE_OBJECT_UNSUPPORTED");
            }
        }
        links.validate();
    }

    public static String decode(String name, byte[] bytes) {
        String value = new String(bytes, StandardCharsets.UTF_8);
        if (!Arrays.equals(bytes, value.getBytes(StandardCharsets.UTF_8))) throw invalid(name, "SYMLINK_TARGET_INVALID");
        return value;
    }

    public static String read(Path file) throws IOException {
        Path raw = Files.readSymbolicLink(file);
        String value = raw.toString();
        if (value.indexOf('\uFFFD') >= 0 && !raw.equals(Path.of(value)))
            throw invalid(file.getFileName().toString(),"SYMLINK_TARGET_INVALID");
        return value;
    }

    /** 仅用于已经整树校验过的目标。Path.of 会规范化重复分隔符和尾斜杠。 */
    static void create(Path file, String value) throws IOException {
        Path target = Path.of(value);
        if (target.toString().equals(value)) {
            Files.createSymbolicLink(file, target);
        } else {
            Process link = new ProcessBuilder("/usr/bin/ln","-sT","--",value,file.toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (!link.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) || link.exitValue()!=0)
                    throw new IOException("SOURCE_LINK_CREATE_FAILED");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("SOURCE_LINK_CREATE_INTERRUPTED",ex);
            } finally {
                link.destroyForcibly();
            }
        }
        if (!value.equals(read(file))) throw new IOException("SOURCE_LINK_CHANGED");
    }

    /** 在受控工作区内拷贝源码或合并优化结果，不经任何链接祖先写入。 */
    public static void copyTree(Path source, Path target) throws IOException {
        check(source);
        check(target);
        try (var paths = Files.walk(source)) {
            for (var it = paths.iterator(); it.hasNext();) {
                Path file = it.next();
                if (Files.isDirectory(file,LinkOption.NOFOLLOW_LINKS)) continue;
                Path dest = target.resolve(source.relativize(file));
                if (crosses(target,dest.getParent())) throw invalid(".", "SYMLINK_PARENT");
                Files.createDirectories(dest.getParent());
                Files.copy(file,dest,LinkOption.NOFOLLOW_LINKS,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
        check(target);
    }

    public static boolean crosses(Path root, Path path) {
        if (Files.isSymbolicLink(root)) return true;
        Path current = root;
        for (Path part : root.relativize(path)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) return true;
        }
        return false;
    }

    static ApiException invalid(String path, String reason) {
        boolean outside = reason.equals("SYMLINK_OUTSIDE_PROJECT");
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "SOURCE_OBJECT_UNSUPPORTED",
                outside ? "源码软链接指向项目外部" : "源码软链接无法安全保存",
                Map.of("messageEn", outside ? "Source symlink points outside the project" : "Source symlink cannot be safely preserved",
                        "relativePath",path.replaceAll("\\p{Cntrl}","?"),"mode",MODE,"reasonCode",reason));
    }
}
