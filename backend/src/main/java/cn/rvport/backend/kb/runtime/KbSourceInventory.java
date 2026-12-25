package cn.rvport.backend.kb.runtime;

import cn.rvport.backend.analysis.AnalysisInputPlan;
import cn.rvport.backend.source.baseline.SourceLinks;
import cn.rvport.backend.common.error.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 只描述和约束交给 Scanner 的源码范围，不实现扫描或问题判定。 */
final class KbSourceInventory {
    private KbSourceInventory() { }

    record Inventory(List<Map<String, Object>> files, List<String> excludedPaths, Map<String, Object> scanScope) {
        Map<String, Object> coverage() {
            Map<String, Integer> counts = new LinkedHashMap<>();
            Map<String, Integer> languages = new LinkedHashMap<>();
            for (var file : files) {
                counts.merge(file.get("status").toString(), 1, Integer::sum);
                if ("PLANNED".equals(file.get("status")))
                    for (String language : castLanguages(file)) languages.merge(language, 1, Integer::sum);
            }
            return Map.of("denominatorKnown", false, "knownSourceFileCount", files.size(),
                    "manifestFileCounts", counts, "plannedFilesByLanguage", languages, "files", files,
                    "byLanguage", cn.rvport.backend.analysis.AnalysisFileCoverage.byLanguage(files), "scanScope", scanScope);
        }
        @SuppressWarnings("unchecked")
        private List<String> castLanguages(Map<String, Object> file) { return (List<String>) file.get("selectedLanguages"); }
    }

    static Inventory inspect(Path root, AnalysisInputPlan.Identity identity, int limit) throws IOException {
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root) || limit < 1)
            throw new IOException("ANALYSIS_SOURCE_INPUT_INVALID");
        List<Map<String, Object>> files = new ArrayList<>();
        List<String> excluded = new ArrayList<>(identity.excludePaths());
        @SuppressWarnings("unchecked") var selected = (List<String>) identity.scanScope().get("paths");
        boolean scoped = "PATHS".equals(identity.scanScope().get("mode"));
        int[] counts = new int[3]; // 实际访问条目、进入目录、剪枝目录；不推测排除后代数量
        List<String> pruned = new ArrayList<>();
        var links = new SourceLinks();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            private String check(Path path, BasicFileAttributes attrs) throws IOException {
                if (++counts[0] > limit) throw new IOException("ANALYSIS_SOURCE_MANIFEST_LIMIT_EXCEEDED");
                String relative = root.relativize(path).toString().replace('\\', '/');
                if (relative.contains(":") || relative.chars().anyMatch(Character::isISOControl))
                    throw new IOException("ANALYSIS_SOURCE_INPUT_INVALID");
                return relative;
            }
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) throws IOException {
                if (path.equals(root)) {
                    counts[1]++;
                    return FileVisitResult.CONTINUE;
                }
                String relative = check(path, attrs);
                boolean outOfScope = scoped && !matches(relative, selected)
                        && selected.stream().noneMatch(value -> value.startsWith(relative + "/"));
                if (matches(relative, identity.excludePaths()) || outOfScope) {
                    if (outOfScope) excluded.add(relative);
                    counts[2]++;
                    if (pruned.size() < 16) pruned.add(relative);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                counts[1]++;
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                String relative = check(path, attrs);
                if (attrs.isSymbolicLink()) {
                    // 固定树在导入时已完整校验。清单只计实际访问的链接，不进入剪枝子树。
                    try {
                        links.add(relative, SourceLinks.read(path));
                    } catch (ApiException ex) {
                        throw new IOException("ANALYSIS_SOURCE_INPUT_INVALID", ex);
                    }
                    excluded.add(relative);
                    return FileVisitResult.CONTINUE;
                }
                if (!attrs.isRegularFile()) throw new IOException("ANALYSIS_SOURCE_INPUT_INVALID");
                List<String> languages = languages(path.getFileName().toString());
                String status = "PLANNED";
                if (matches(relative, identity.excludePaths())) status = "EXCLUDED";
                else if (scoped && !matches(relative, selected)) {
                    status = "NOT_SELECTED";
                    excluded.add(relative);
                } else if (languages.isEmpty()) status = "UNSUPPORTED";
                else if (languages.stream().noneMatch(identity.effectiveLanguages()::contains)) status = "NOT_SELECTED";
                files.add(Map.of("path", relative, "languages", languages,
                        "selectedLanguages", languages.stream().filter(identity.effectiveLanguages()::contains).toList(), "status", status));
                return FileVisitResult.CONTINUE;
            }
        });
        try {
            links.validate();
        } catch (ApiException ex) {
            throw new IOException("ANALYSIS_SOURCE_INPUT_INVALID", ex);
        }
        files.sort(java.util.Comparator.comparing(value -> value.get("path").toString()));
        List<String> finalExcludes = excluded.stream().distinct().sorted().toList();
        if (finalExcludes.size() > 4096 || finalExcludes.stream().mapToInt(value ->
                value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1).sum() > 131072)
            throw new IOException("ANALYSIS_SOURCE_MANIFEST_LIMIT_EXCEEDED");
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("producer", "backend-source-inventory-v1");
        // 未识别为源码的文件仍可能是 Scanner 支持的构建输入，不能据此声称范围为空。
        scope.put("reasonCodes", files.stream().allMatch(file ->
                List.of("EXCLUDED", "NOT_SELECTED").contains(file.get("status")))
                ? List.of("EMPTY_SCAN_SCOPE") : List.of());
        scope.put("visitedDirectoryCount", counts[1]);
        scope.put("enumeratedFileCount", files.size());
        scope.put("prunedDirectoryCount", counts[2]);
        scope.put("prunedDirectoryExamples", pruned.stream().sorted().toList());
        scope.put("prunedExamplesOmittedCount", counts[2] - pruned.size());
        scope.put("excludedDescendantFileCount", null);
        scope.put("analyzedFileCount", null);
        scope.put("denominatorKnown", false);
        scope.put("message", "仅统计实际枚举文件；排除子树未遍历，后代文件数和实际分析数未知。");
        scope.put("message_en", "Only enumerated files are counted; pruned descendants and analyzed file counts are unknown.");
        return new Inventory(List.copyOf(files), finalExcludes, java.util.Collections.unmodifiableMap(scope));
    }

    private static boolean matches(String path, List<String> prefixes) {
        return prefixes.stream().anyMatch(prefix -> path.equals(prefix) || path.startsWith(prefix + "/"));
    }

    private static List<String> languages(String name) {
        int dot = name.lastIndexOf('.');
        String suffix = dot < 0 ? "" : name.substring(dot).toLowerCase(java.util.Locale.ROOT);
        return switch (suffix) {
            case ".c" -> List.of("c");
            case ".cc", ".cpp", ".cxx" -> List.of("cpp");
            case ".h", ".hh", ".hpp", ".hxx", ".inc" -> List.of("c", "cpp");
            case ".rs" -> List.of("rust");
            case ".go" -> List.of("go");
            case ".java" -> List.of("java");
            case ".py", ".pyx" -> List.of("python");
            case ".s", ".asm" -> List.of("asm");
            default -> List.of();
        };
    }
}
