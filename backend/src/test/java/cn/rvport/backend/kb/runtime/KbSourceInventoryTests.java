package cn.rvport.backend.kb.runtime;

import static org.assertj.core.api.Assertions.*;
import cn.rvport.backend.analysis.AnalysisInputPlan;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KbSourceInventoryTests {
    @TempDir Path root;

    private AnalysisInputPlan.Identity identity(String language, Map<String, Object> scope, List<String> excludes) {
        return AnalysisInputPlan.Identity.of(language, "x86", "riscv64", scope, excludes, "rules@1");
    }

    @Test void languageCountsAreFilesAndDoNotInventAnalyzedTranslationUnits() throws Exception {
        for (String name : List.of("a.c", "b.cc", "c.cpp", "d.cxx", "a.h", "b.hh", "c.hpp", "d.hxx", "e.inc",
                "a.rs", "a.go", "a.java", "a.py", "a.pyx", "a.s", "b.S", "c.asm", "README", "a.txt"))
            Files.writeString(root.resolve(name), "content");
        var found = KbSourceInventory.inspect(root,
                identity("c,cpp,rust,go,java,python,asm", Map.of("mode", "ALL"), List.of()), 100);
        assertThat(found.files()).hasSize(19);
        assertThat(found.coverage()).containsEntry("denominatorKnown", false)
                .containsEntry("manifestFileCounts", Map.of("PLANNED", 17, "UNSUPPORTED", 2))
                .containsEntry("plannedFilesByLanguage", Map.of("c", 6, "cpp", 8, "rust", 1, "go", 1, "java", 1, "python", 2, "asm", 3))
                .doesNotContainKeys("analyzedTuCount", "analyzedFileCount");
        assertThat(found.excludedPaths()).isEmpty();
    }

    @Test void scopeComplementAndExactExclusionsMatchRootRelativePaths() throws Exception {
        Files.createDirectories(root.resolve("src/nested"));
        for (String name : List.of("src/a.c", "src/nested/b.c", "src/c.py", "outside.c", "single.c"))
            Files.writeString(root.resolve(name), "content");
        var found = KbSourceInventory.inspect(root, identity("c", Map.of("mode", "PATHS", "paths", List.of("src", "single.c")),
                List.of("src/nested")), 100);
        assertThat(found.coverage()).containsEntry("manifestFileCounts", Map.of("PLANNED", 2, "NOT_SELECTED", 2));
        assertThat(found.scanScope()).containsEntry("prunedDirectoryCount", 1).containsEntry("excludedDescendantFileCount", null);
        assertThat(found.excludedPaths()).containsExactly("outside.c", "src/nested");
        assertThat(found.files().stream().filter(file -> "PLANNED".equals(file.get("status")))).extracting(file -> file.get("path"))
                .containsExactly("single.c", "src/a.c");
        var empty = KbSourceInventory.inspect(Files.createDirectory(root.resolve("empty")), identity("c", Map.of("mode", "ALL"), List.of()), 1);
        assertThat(empty.coverage()).containsEntry("knownSourceFileCount", 0);
    }

    @Test void buildOnlyInputIsNotReportedAsEmptySourceScope() throws Exception {
        var id=identity("c",Map.of("mode","ALL"),List.of());
        assertThat(KbSourceInventory.inspect(root,id,10).scanScope()).containsEntry("reasonCodes",List.of("EMPTY_SCAN_SCOPE"));
        Files.writeString(root.resolve("CMakeLists.txt"),"add_compile_options(-mavx2)");
        assertThat(KbSourceInventory.inspect(root,id,10).scanScope()).containsEntry("reasonCodes",List.of());
        var excluded=identity("c",Map.of("mode","ALL"),List.of("CMakeLists.txt"));
        assertThat(KbSourceInventory.inspect(root,excluded,10).scanScope()).containsEntry("reasonCodes",List.of("EMPTY_SCAN_SCOPE"));
    }

    @Test void skipsInternalAliasesAndCyclesWithoutDuplicatingSourceFiles() throws Exception {
        var id = identity("c", Map.of("mode","ALL"), List.of());
        Files.writeString(root.resolve("main.c"),"int main(){}");
        Files.createSymbolicLink(root.resolve("alias.c"),Path.of("main.c"));
        Files.createSymbolicLink(root.resolve("back"),Path.of("."));
        Files.createSymbolicLink(root.resolve("dangling"),Path.of("missing"));
        var inventory=KbSourceInventory.inspect(root,id,4);
        assertThat(inventory.files()).extracting(f->f.get("path")).containsExactly("main.c");
        assertThat(inventory.excludedPaths()).containsExactly("alias.c","back","dangling");
        Files.createSymbolicLink(root.resolve("outside"),Path.of("back/../x"));
        assertThatThrownBy(()->KbSourceInventory.inspect(root,id,5)).hasMessageContaining("INVALID");
    }

    @Test void rejectsUnboundedUnsafeAndSpecialInputs() throws Exception {
        var id = identity("c", Map.of("mode", "ALL"), List.of());
        assertThatThrownBy(() -> KbSourceInventory.inspect(root.resolve("absent"), id, 1)).hasMessageContaining("INVALID");
        assertThatThrownBy(() -> KbSourceInventory.inspect(root, id, 0)).hasMessageContaining("INVALID");
        Files.writeString(root.resolve("a.c"), "x");
        Files.writeString(root.resolve("b.c"), "x");
        assertThatThrownBy(() -> KbSourceInventory.inspect(root, id, 1)).hasMessageContaining("LIMIT_EXCEEDED");
        Path link = Files.createSymbolicLink(root.resolve("link"), root.resolve("a.c"));
        assertThatThrownBy(() -> KbSourceInventory.inspect(root, id, 100)).hasMessageContaining("INVALID");
        assertThatThrownBy(() -> KbSourceInventory.inspect(link, id, 100)).hasMessageContaining("INVALID");
        Files.delete(link);
        for (String invalid : List.of("bad:name.c", "bad\nname.c")) {
            Path file = Files.writeString(root.resolve(invalid), "x");
            assertThatThrownBy(() -> KbSourceInventory.inspect(root, id, 100)).hasMessageContaining("INVALID");
            Files.delete(file);
        }
        Path fifo = root.resolve("pipe");
        assertThat(new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor()).isZero();
        assertThatThrownBy(() -> KbSourceInventory.inspect(root, id, 100)).hasMessageContaining("INVALID");
    }

    @Test void pruningDoesNotVisitDescendantsOrSpendTheirBudget() throws Exception {
        Files.createDirectories(root.resolve("drivers/deep"));
        Files.createDirectories(root.resolve("src/drivers"));
        Files.writeString(root.resolve("main.c"), "x");
        Files.writeString(root.resolve("src/drivers/kept.c"), "x");
        for (int index = 0; index < 1000; index++)
            Files.writeString(root.resolve("drivers/deep/" + index + ".c"), "x");
        // 若进入剪枝子树，预算与符号链接检查都会失败。
        Files.createSymbolicLink(root.resolve("drivers/unsafe"), root.resolve("missing"));
        var found = KbSourceInventory.inspect(root, identity("c", Map.of("mode", "ALL"), List.of("drivers")), 5);
        assertThat(found.files()).extracting(file -> file.get("path")).containsExactly("main.c", "src/drivers/kept.c");
        assertThat(found.scanScope()).containsEntry("visitedDirectoryCount", 3)
                .containsEntry("prunedDirectoryCount", 1).containsEntry("enumeratedFileCount", 2)
                .containsEntry("denominatorKnown", false).containsEntry("analyzedFileCount", null);
        assertThat(found.excludedPaths()).containsExactly("drivers");
    }

    @Test void pathSelectionVisitsAncestorsAndUsesCompactDirectoryComplement() throws Exception {
        for (String relative : List.of("src/deep/a.c", "src/deep/b.c", "src/other/c.c", "vendor/deep/d.c", "src_extra/e.c")) {
            Files.createDirectories(root.resolve(relative).getParent());
            Files.writeString(root.resolve(relative), "x");
        }
        var found = KbSourceInventory.inspect(root,
                identity("c", Map.of("mode", "PATHS", "paths", List.of("src/deep/a.c")), List.of()), 100);
        assertThat(found.files()).extracting(file -> file.get("path")).containsExactly("src/deep/a.c", "src/deep/b.c");
        assertThat(found.excludedPaths()).containsExactly("src/deep/b.c", "src/other", "src_extra", "vendor");
        assertThat(found.scanScope()).containsEntry("prunedDirectoryCount", 3);
        var empty = KbSourceInventory.inspect(root,
                identity("c", Map.of("mode", "PATHS", "paths", List.of("absent")), List.of()), 10);
        assertThat(empty.files()).isEmpty();
        assertThat(empty.excludedPaths()).containsExactly("src", "src_extra", "vendor");
    }

    @Test void exactFileExclusionAndUnknownStatisticsRemainBounded() throws Exception {
        Files.writeString(root.resolve("skip.c"), "x");
        for (int i = 0; i < 40; i++) Files.createDirectory(root.resolve("dir" + i));
        var found = KbSourceInventory.inspect(root, identity("c", Map.of("mode", "PATHS", "paths", List.of("skip.c")), List.of("skip.c")), 100);
        assertThat(found.coverage()).containsEntry("manifestFileCounts", Map.of("EXCLUDED", 1));
        assertThat((List<?>) found.scanScope().get("prunedDirectoryExamples")).hasSize(16);
        assertThat(found.scanScope()).containsEntry("prunedExamplesOmittedCount", 24);
        assertThatThrownBy(() -> found.scanScope().put("analyzedFileCount", 1)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void complementOverflowFailsWithoutSilentlyBroadeningScope() throws Exception {
        for (int i = 0; i < 4097; i++) Files.createDirectory(root.resolve("d" + i));
        var id = identity("c", Map.of("mode", "PATHS", "paths", List.of("absent")), List.of());
        assertThatThrownBy(() -> KbSourceInventory.inspect(root, id, 5000)).hasMessageContaining("LIMIT_EXCEEDED");
    }

    @Test void largePrunedTreesKeepManifestAndArgumentsConstant() throws Exception {
        Files.createDirectory(root.resolve("src"));
        Files.createDirectory(root.resolve("drivers"));
        for (int i = 0; i < 1000; i++) Files.writeString(root.resolve("src/unit" + i + ".c"), "int value;");
        var id = identity("c", Map.of("mode", "ALL"), List.of("drivers"));
        List<Map<String, Object>> previous = null;
        int created = 0;
        for (int size : List.of(1000, 10000, 100000)) {
            while (created < size) Files.createFile(root.resolve("drivers/excluded" + created++ + ".c"));
            // 若枚举任何排除后代，固定预算必然失败。对三档规模分别测量三次，生成不计时。
            for (int repeat = 0; repeat < 3; repeat++) {
                long started = System.nanoTime();
                var inventory = KbSourceInventory.inspect(root, id, 1002);
                assertThat(inventory.files()).hasSize(1000);
                assertThat(inventory.excludedPaths()).containsExactly("drivers");
                assertThat(inventory.scanScope()).containsEntry("visitedDirectoryCount", 2).containsEntry("prunedDirectoryCount", 1);
                if (previous != null) assertThat(inventory.files()).isEqualTo(previous);
                previous = inventory.files();
                System.out.println("KB_EXCLUSION_SCALE excluded=" + size + " repeat=" + repeat
                        + " manifest=1000 argvRules=1 elapsedNanos=" + (System.nanoTime() - started));
            }
        }
    }

    @Test void sharedVectorsKeepExistingRootRelativeApiSemantics() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("src/test/fixtures/kb_exclusion_vectors.json"));
        assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)))
                .isEqualTo("7f2d7383a75b045d62d2aa8a8d579d3bb0107a3cf6e060f542deec576a15be9f");
        var vectors = new com.fasterxml.jackson.databind.ObjectMapper().readTree(bytes);
        for (var vector : vectors.get("cases")) {
            // HTTP 没有目录名字段；非法/CLI 特有原始形式由工具验证，后端仅消费既有规范路径。
            if (vector.path("invalid").asBoolean() || !vector.get("names").isEmpty()) continue;
            Path base = Files.createDirectory(root.resolve(vector.get("id").asText()));
            String candidate = vector.get("candidate").asText();
            Files.createDirectories(base.resolve(candidate).getParent());
            Files.writeString(base.resolve(candidate), "x");
            var paths = vector.has("normalizedPaths") ? vector.get("normalizedPaths") : vector.get("paths");
            List<String> excludes = new java.util.ArrayList<>();
            paths.forEach(value -> excludes.add(value.asText()));
            var found = KbSourceInventory.inspect(base, identity("c,cpp", Map.of("mode", "ALL"), excludes), 100);
            boolean retained = found.files().stream().anyMatch(file -> candidate.equals(file.get("path")) && !"EXCLUDED".equals(file.get("status")));
            assertThat(!retained).as(vector.get("id").asText()).isEqualTo(vector.get("excluded").asBoolean());
        }
    }
}
