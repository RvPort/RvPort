package cn.rvport.backend.source.baseline;

import cn.rvport.backend.source.submodule.SubmoduleFailure;
import cn.rvport.backend.source.submodule.SubmodulePath;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 只处理已固定的 Git 对象；网络获取由上层负责。 */
@Component
public class SubmoduleTree {
    public record Link(String path, String commit, String url) { }
    private record ObjectEntry(String mode, String type, String object, String path) { }
    private final ManagedGitProcess process;
    private final ManagedSourceGit git;
    public SubmoduleTree(ManagedGitProcess process, ManagedSourceGit git) { this.process = process; this.git = git; }

    public List<Link> links(Path repository, String commit) {
        var entries = entries(repository, commit, true);
        var links = entries.stream().filter(e -> e.mode.equals("160000") && e.type.equals("commit")).toList();
        var config = entries.stream().filter(e -> e.path.equals(".gitmodules")).findFirst().orElse(null);
        if (config == null) {
            if (!links.isEmpty()) throw invalid();
            return List.of();
        }
        if (!config.type.equals("blob") || !config.mode.equals("100644")) throw invalid();
        Map<String, Map<String, String>> sections = configuration(repository, commit);
        Map<String, String> byPath = new LinkedHashMap<>();
        for (var section : sections.values()) {
            String path = SubmodulePath.require(section.get("path")), url = section.get("url");
            if (url == null || url.isBlank() || byPath.putIfAbsent(path, url) != null) throw invalid();
        }
        if (byPath.size() != links.size()) throw invalid();
        List<Link> result = new ArrayList<>();
        for (var link : links) {
            String url = byPath.remove(link.path);
            if (url == null) throw invalid();
            result.add(new Link(link.path, link.object, url));
        }
        return List.copyOf(result);
    }

    private Map<String, Map<String, String>> configuration(Path repository, String commit) {
        String raw;
        try { raw = text(process.run(repository, null, 1024 * 1024, "config", "--null", "--blob", commit + ":.gitmodules", "--list")); }
        catch (IllegalStateException ex) { throw invalid(); }
        return parse(raw, false);
    }

    /** 读取暂存区内的普通配置文件，不加载 include 或运行更新命令。 */
    public Map<String,Map<String,String>> archiveSections(Path file) {
        return parse(text(process.run(null,null,1024*1024,"config","--no-includes","--file",
                file.toAbsolutePath().toString(),"--null","--list")), true);
    }

    public void removeSection(Path file, String section) {
        process.run(null,null,4096,"config","--no-includes","--file",file.toString(),"--remove-section",section);
    }

    public String lockedUrl(Path repository,String commit,String path) {
        var matches=configuration(repository,commit).values().stream().filter(s->path.equals(s.get("path"))).toList();
        if (matches.size()!=1) throw invalid();
        return matches.getFirst().get("url");
    }

    public String lockedCommit(Path repository,String commit,String path) {
        return entries(repository,commit,true).stream()
                .filter(e->e.mode.equals("160000") && e.type.equals("commit") && path.equals(e.path))
                .map(ObjectEntry::object).findFirst().orElseThrow(SubmoduleTree::invalid);
    }

    private Map<String, Map<String,String>> parse(String raw, boolean archive) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String entry : raw.split("\0")) {
            if (entry.isEmpty()) continue;
            int newline = entry.indexOf('\n');
            String key = newline < 0 ? entry : entry.substring(0, newline);
            if (!key.startsWith("submodule.")) continue;
            int last = key.lastIndexOf('.');
            if (last <= 10) throw invalid();
            String field = key.substring(last + 1), name = key.substring(0, last);
            if (archive && field.equals("update") && entry.substring(newline+1).startsWith("!")) throw invalid();
            Map<String, String> fields = result.computeIfAbsent(name, ignored -> new LinkedHashMap<>());
            if ((field.equals("path") || field.equals("url")) && (newline < 0 || fields.putIfAbsent(field, entry.substring(newline + 1)) != null)) throw invalid();
        }
        return result;
    }

    public String flatten(Path repository, String commit, Map<String, String> replacements) throws IOException {
        // TODO：当前暂将 Git 子模块展开为普通目录，纳入父项目统一版本管理。后续应建立迁移项目之间的依赖关系：
        // 为子模块创建或关联独立迁移项目，优先完成依赖项目的迁移并发布可用结果，再将固定的依赖结果接入父项目，
        // 继续父项目迁移。本次不实现跨项目编排。
        Map<String, String> remaining = new LinkedHashMap<>(replacements);
        String result = rewrite(repository, commit, "", remaining);
        if (!remaining.isEmpty()) throw invalid();
        return result;
    }

    private String rewrite(Path repository, String tree, String prefix, Map<String, String> replacements) throws IOException {
        var output = new ByteArrayOutputStream();
        for (ObjectEntry entry : entries(repository, tree, false)) {
            String path = prefix + entry.path, mode = entry.mode, type = entry.type, object = entry.object;
            if (mode.equals("160000")) {
                object = replacements.remove(path);
                if (object == null) throw invalid();
                mode = "040000"; type = "tree";
            } else if (type.equals("tree")) {
                object = rewrite(repository, object, path + "/", replacements);
            } else if (prefix.isEmpty() && entry.path.equals(".gitmodules")) {
                byte[] content = cleanConfig(repository, tree, git.blob(repository, object));
                if (content.length == 0) continue;
                object = text(process.run(repository, content, 4096, "hash-object", "-w", "--stdin")).trim();
            }
            output.write((mode + " " + type + " " + object + "\t" + entry.path + "\0").getBytes(StandardCharsets.UTF_8));
        }
        return text(process.run(repository, output.toByteArray(), 4096, "mktree", "-z")).trim();
    }

    private byte[] cleanConfig(Path repository, String commit, byte[] input) throws IOException {
        Path file = Files.createTempFile(repository, "rvport-modules-", ".config");
        try {
            Files.write(file, input);
            for (String section : configuration(repository, commit).keySet())
                removeSection(file, section);
            byte[] content = Files.readAllBytes(file);
            return new String(content, StandardCharsets.UTF_8).isBlank() ? new byte[0] : content;
        } finally { Files.deleteIfExists(file); }
    }

    public void importObjects(Path destination, Path source, String commit) {
        SourceWorkspace.requireCommit(commit);
        process.run(destination, null, 65536, "fetch", "--no-tags", "--no-write-fetch-head", "--", source.toAbsolutePath().toString(), commit);
    }

    public String commit(Path repository, String tree, String parent, String identity) {
        SourceWorkspace.requireCommit(tree); SourceWorkspace.requireCommit(parent);
        // 固定平台身份、父提交和消息使同一 import 的恢复产生同一提交，不依赖当前时钟。
        String payload = "tree " + tree + "\nparent " + parent + "\nauthor RvPort <source@rvport.invalid> 0 +0000\n"
                + "committer RvPort <source@rvport.invalid> 0 +0000\n\nFlatten Git submodules: " + identity + "\n";
        String commit = text(process.run(repository, payload.getBytes(StandardCharsets.UTF_8), 4096, "hash-object", "-t", "commit", "-w", "--stdin")).trim();
        git.protect(repository, commit);
        return commit;
    }

    private List<ObjectEntry> entries(Path repository, String tree, boolean recursive) {
        SourceWorkspace.requireCommit(tree);
        String[] args = recursive ? new String[]{"ls-tree", "-r", "-z", tree} : new String[]{"ls-tree", "-z", tree};
        List<ObjectEntry> result = new ArrayList<>();
        for (String entry : text(process.run(repository, null, 16 * 1024 * 1024, args)).split("\0")) {
            if (entry.isEmpty()) continue;
            int tab = entry.indexOf('\t');
            if (tab < 0) throw invalid();
            String[] metadata = entry.substring(0, tab).split(" ");
            if (metadata.length != 3) throw invalid();
            String path = SubmodulePath.require(entry.substring(tab + 1));
            SourceWorkspace.requireCommit(metadata[2]);
            result.add(new ObjectEntry(metadata[0], metadata[1], metadata[2], path));
        }
        return result;
    }
    private static String text(byte[] input) { return new String(input, StandardCharsets.UTF_8); }
    private static SubmoduleFailure invalid() {
        return new SubmoduleFailure("SOURCE_SUBMODULE_CONFIG_INVALID", "SUBMODULE_DISCOVERY", "", null, "INVALID_CONFIGURATION", false);
    }
}
