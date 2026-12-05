package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;

import cn.rvport.backend.kb.FindingView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AiMigrationProjectorTest {

    private static final UUID SCAN_RUN = UUID.randomUUID();

    @Test
    void projectsBaseMappingAndItemIdentityTrack() {
        FindingView finding = finding("f1", evidence(Map.of(
                "scannerFindingId", "finding:abc",
                "factKind", "intrinsic_call",
                "symbol", "_mm256_add_epi32",
                "matchedText", "_mm256_add_epi32",
                "actionable", true,
                "blocking", true)), "src/sse.c", 56, "high");

        AiMigrationProjector.Projection projection = AiMigrationProjector.project(SCAN_RUN, List.of(finding));

        assertThat(projection.schemaVersion()).isEqualTo("ai-migration.v1");
        assertThat(projection.scanRunId()).isEqualTo(SCAN_RUN);
        assertThat(projection.suggestionClass()).hasSize(1);
        AiMigrationProjector.Item item = projection.suggestionClass().get(0);
        assertThat(item.id()).isEqualTo("finding:abc");
        assertThat(item.sourceFindingIds()).containsExactly(finding.id());
        assertThat(item.id()).isNotEqualTo(finding.id().toString());
        assertThat(item.status()).isEqualTo("TODO");
        assertThat(item.solverType()).isEqualTo(1);
        assertThat(item.file()).isEqualTo("src/sse.c");
        assertThat(item.startLine()).isEqualTo(56);
        assertThat(item.symbol()).isEqualTo("_mm256_add_epi32");
        assertThat(item.matchedText()).isEqualTo("_mm256_add_epi32");
        assertThat(item.severity()).isEqualTo("high");
        assertThat(item.blocking()).isTrue();
        assertThat(item.uncertain()).isFalse();
        assertThat(item.description()).isEqualTo("标题：原因");
        assertThat(item.migrationSuggestion()).isEqualTo("建议");
        assertThat(item.evidence()).containsExactly(new AiMigrationProjector.EvidenceRef("src/sse.c", 56, "sym-f1"));
    }

    @Test
    void coversUncertainFindingTypeWhitelistBranches() {
        assertThat(AiMigrationProjector.UNCERTAIN_FINDING_TYPES).contains("x86_intrinsic_reference",
                "x86_builtin_reference", "x86_vector_type_reference", "x86_header_reference",
                "x86_assembly_instruction", "x86_register_reference", "x86_cpu_platform_api",
                "x86_compiler_flag", "x86_platform_macro_reference", "x86_target_feature",
                "x86_architecture_alias");
        assertThat(AiMigrationProjector.UNCERTAIN_FINDING_TYPES).doesNotContain("x86_comment_hint",
                "hint", "some_other_type", "inline_asm_candidate");
    }

    @Test
    void passesArchUncertainTypesAndMarksUncertain() {
        FindingView uncertainIntrinsic = finding("u1", evidence(Map.of(
                "scannerFindingId", "finding:ui",
                "factKind", "intrinsic_call",
                "findingType", "x86_intrinsic_reference",
                "actionable", false,
                "archReachability", "unknown",
                "conclusionStatus", "unknown")), "src/u.c", 1, "high");
        FindingView targetAttr = finding("u2", evidence(Map.of(
                "scannerFindingId", "finding:ta",
                "factKind", "architecture_probe",
                "findingType", "x86_target_feature",
                "actionable", false,
                "archReachability", "not_selected")), "src/t.c", 2, "medium");

        AiMigrationProjector.Projection projection = AiMigrationProjector.project(SCAN_RUN, List.of(uncertainIntrinsic, targetAttr));

        assertThat(projection.suggestionClass()).hasSize(2);
        assertThat(projection.suggestionClass()).allSatisfy(item -> assertThat(item.uncertain()).isTrue());
    }

    @Test
    void stillFiltersCommentHintsAndNonArchitecturalTypes() {
        FindingView commentHint = finding("h1", evidence(Map.of(
                "scannerFindingId", "finding:ch",
                "factKind", "macro_invocation",
                "findingType", "x86_comment_hint",
                "actionable", false)), "src/c.c", 1, "low");
        FindingView unknownKind = finding("h2", evidence(Map.of(
                "scannerFindingId", "finding:uk",
                "factKind", "macro_invocation",
                "actionable", false)), "src/k.c", 1, "low");

        AiMigrationProjector.Projection projection = AiMigrationProjector.project(SCAN_RUN, List.of(commentHint, unknownKind));

        assertThat(projection.suggestionClass()).isEmpty();
    }

    @Test
    void filtersOutNonActionableItems() {
        FindingView notActionable = finding("f1", evidence(Map.of(
                "scannerFindingId", "finding:na",
                "factKind", "intrinsic_call",
                "actionable", false)), "src/a.c", 1, "high");
        FindingView inactive = finding("f2", evidence(Map.of(
                "scannerFindingId", "finding:in",
                "factKind", "macro_invocation",
                "actionable", true,
                "conclusionStatus", "inactive")), "src/b.h", 2, "medium");
        FindingView hint = finding("f3", evidence(Map.of(
                "scannerFindingId", "finding:hint",
                "factKind", "macro_invocation")), "src/c.c", 3, "info");
        FindingView testAsset = finding("f4", evidence(Map.of(
                "scannerFindingId", "finding:ta",
                "factKind", "test_asset",
                "actionable", true)), "tests/d.py", 4, "low");

        AiMigrationProjector.Projection projection = AiMigrationProjector.project(SCAN_RUN,
                List.of(notActionable, inactive, hint, testAsset));

        assertThat(projection.suggestionClass()).isEmpty();
    }

    @Test
    void deduplicatesByScannerFindingIdAndMergesSourceFindingIds() {
        FindingView first = finding("f1", evidence(Map.of(
                "scannerFindingId", "finding:dup",
                "factKind", "macro_invocation",
                "actionable", true)), "src/x.h", 10, "medium");
        FindingView second = finding("f2", evidence(Map.of(
                "scannerFindingId", "finding:dup",
                "factKind", "macro_invocation",
                "actionable", true)), "src/x.h", 10, "medium");

        AiMigrationProjector.Projection projection = AiMigrationProjector.project(SCAN_RUN, List.of(first, second));

        assertThat(projection.suggestionClass()).hasSize(1);
        assertThat(projection.suggestionClass().get(0).sourceFindingIds())
                .containsExactlyInAnyOrder(first.id(), second.id());
    }

    @Test
    void solverTypeOutputsIntegerPerSkillProtocol() {
        // 1 内联函数 / 3 宏 / 4 内联汇编 / 5 汇编文件 / 0 Makefile / 10 构建脚本
        assertThat(solverFor("vector_type", "src/v.c", "high")).isEqualTo(1);
        assertThat(solverFor("intrinsic_call", "src/i.c", "high")).isEqualTo(1);
        assertThat(solverFor("macro_replacement", "src/m.h", "medium")).isEqualTo(3);
        // 头文件包含只动预处理行，归宏类（技能协议没有独立的头文件类型）
        assertThat(solverFor("header_include", "src/h.h", "low")).isEqualTo(14);
        assertThat(solverFor("compiler_flag", "CMakeLists.txt", "medium")).isEqualTo(10);
        assertThat(solverFor("compiler_flag", "cmake/toolchain.cmake", "medium")).isEqualTo(10);
        assertThat(solverFor("build_argument", "Makefile", "medium")).isEqualTo(0);
        assertThat(solverFor("build_argument", "GNUmakefile", "medium")).isEqualTo(0);
        // 汇编文件后缀（含大写 .S）
        assertThat(solverFor("architecture_probe", "src/kern.S", "high", "x86_assembly_instruction")).isEqualTo(5);
        assertThat(solverFor("architecture_probe", "src/kern.asm", "high", "x86_assembly_instruction")).isEqualTo(5);
        // 未识别的类型不套用最重的汇编流程
        assertThat(solverFor("totally_unknown_kind", "src/u.c", "high")).isEqualTo(4);
        assertThat(solverFor(null, "src/u.c", "high")).isEqualTo(4);
    }

    @Test
    void routesProbeAsmFilesBySuffix() {
        assertThat(solverFor("architecture_probe", "src/kern.S", "high")).isEqualTo(5);
        assertThat(solverFor("architecture_probe", "src/kern.asm", "high")).isEqualTo(5);
        // 非汇编后缀的探测类当前归内联汇编（factKind 粒度，findingType 细分待技能协议确认后跟进）
        assertThat(solverFor("architecture_probe", "src/inline.c", "high")).isEqualTo(4);
    }

    @Test
    void solverNamesAndDescriptionsMatchIntegersAndUnknownFallsBackToMacros() {
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 0 && e.solverName.equals("MakefileSolver"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 1 && e.solverName.equals("IntrinsicsSolver"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 3 && e.solverName.equals("MacrosSolver"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 4 && e.solverName.equals("InlineAsmSolver"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 5 && e.solverName.equals("AsmFileSolver"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 10 && e.solverName.equals("CMakeSolver"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 0 && e.description.equals("Makefile 架构编译参数"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 1 && e.description.equals("内联函数"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 3 && e.description.equals("宏定义"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 4 && e.description.equals("内联汇编"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 5 && e.description.equals("汇编文件"));
        assertThat(AiMigrationProjector.Solver.values()).anyMatch(e -> e.type == 10 && e.description.equals("CMake 构建系统架构分支"));

    }

    @Test
    void synthesizesDeterministicIdWhenScannerFindingIdMissing() {
        FindingView finding = finding("f1", evidence(Map.of(
                "factKind", "intrinsic_call",
                "actionable", true)), "src/a.c", 7, "high");

        AiMigrationProjector.Projection first = AiMigrationProjector.project(SCAN_RUN, List.of(finding));
        AiMigrationProjector.Projection second = AiMigrationProjector.project(SCAN_RUN, List.of(finding));

        assertThat(first.suggestionClass()).hasSize(1);
        assertThat(first.suggestionClass().get(0).id()).startsWith("finding:").doesNotContain("|");
        assertThat(first.suggestionClass().get(0).id()).isEqualTo(second.suggestionClass().get(0).id());
    }

    @Test
    void projectsUniqueActionableItemsAfterDeduplication() {
        List<FindingView> findings = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            findings.add(finding("f" + i, evidence(Map.of(
                    "scannerFindingId", "finding:n" + i,
                    "factKind", "intrinsic_call",
                    "actionable", true)), "src/f" + i + ".c", i, "high"));
        }
        findings.add(finding("fdup", evidence(Map.of(
                "scannerFindingId", "finding:n0",
                "factKind", "intrinsic_call",
                "actionable", true)), "src/f0.c", 0, "high"));
        findings.add(finding("fskip", evidence(Map.of(
                "scannerFindingId", "finding:skip",
                "factKind", "intrinsic_call",
                "actionable", false)), "src/skip.c", 1, "high"));

        AiMigrationProjector.Projection projection = AiMigrationProjector.project(SCAN_RUN, findings);

        assertThat(projection.suggestionClass()).hasSize(5);
        assertThat(projection.suggestionClass()).allSatisfy(item -> assertThat(item.status()).isEqualTo("TODO"));
        List<String> ids = projection.suggestionClass().stream().map(AiMigrationProjector.Item::id).toList();
        assertThat(ids).doesNotHaveDuplicates();
    }

    @Test
    void coversBoundaryBranches() {
        Map<String, Object> evidence = new HashMap<>();
        evidence.put("scannerFindingId", "   ");
        evidence.put("factKind", "compiler_flag");
        evidence.put("actionable", true);
        evidence.put("blocking", false);
        FindingView nullDescription = new FindingView(
                UUID.randomUUID(), UUID.randomUUID(), SCAN_RUN, UUID.randomUUID(),
                "r1", "c1", "info", "只有标题", null, null, null, null, null,
                evidence, null, "fp1", "DETECTED", null);

        Map<String, Object> noSymbol = new HashMap<>();
        noSymbol.put("scannerFindingId", "finding:nosym");
        noSymbol.put("factKind", "architecture_probe");
        noSymbol.put("actionable", true);
        FindingView symbolFallback = new FindingView(
                UUID.randomUUID(), UUID.randomUUID(), SCAN_RUN, UUID.randomUUID(),
                "r2", "c2", "low", "t", "d", "src/none.c", 1, 1, "fallback-sym",
                noSymbol, null, "fp2", "DETECTED", null);

        AiMigrationProjector.Projection projection = AiMigrationProjector.project(SCAN_RUN,
                List.of(nullDescription, symbolFallback));

        assertThat(projection.suggestionClass()).hasSize(2);
        var first = projection.suggestionClass().stream()
                .filter(i -> "info".equals(i.severity())).findFirst().orElseThrow();
        assertThat(first.solverType()).isEqualTo(0);
        assertThat(first.description()).isEqualTo("只有标题");
        assertThat(first.migrationSuggestion()).isNull();
        assertThat(first.blocking()).isFalse();
        assertThat(first.symbol()).isNull();
        assertThat(first.id()).startsWith("finding:").isNotEqualTo("   ");
        var second = projection.suggestionClass().stream()
                .filter(i -> i.solverType() == 4).findFirst().orElseThrow();
        assertThat(second.symbol()).isEqualTo("fallback-sym");
    }

    @Test
    void handlesNullEvidenceAndBlankDescriptionBranches() {
        FindingView nullEvidence = new FindingView(
                UUID.randomUUID(), UUID.randomUUID(), SCAN_RUN, UUID.randomUUID(),
                "r3", "c3", "high", "无证据", "  ", "src/x.c", 9, 9, "sym-x",
                null, null, "fp3", "DETECTED", null);
        Map<String, Object> oddTypes = new HashMap<>();
        oddTypes.put("scannerFindingId", "finding:odd");
        oddTypes.put("factKind", "header_include");
        oddTypes.put("findingType", "x86_header_reference");
        oddTypes.put("actionable", true);
        oddTypes.put("blocking", 7);
        FindingView odd = new FindingView(
                UUID.randomUUID(), UUID.randomUUID(), SCAN_RUN, UUID.randomUUID(),
                "r4", "c4", "medium", "t4", "d4", "src/y.h", 4, 4, "sym-y",
                oddTypes, null, "fp4", "DETECTED", null);

        AiMigrationProjector.Projection projection = AiMigrationProjector.project(SCAN_RUN, List.of(nullEvidence, odd));

        // null 证据不触发任何过滤分支（actionable 缺失、非 info 级），两个条目都保留
        assertThat(projection.suggestionClass()).hasSize(2);
        var only = projection.suggestionClass().stream()
                .filter(i -> "finding:odd".equals(i.id())).findFirst().orElseThrow();
        assertThat(only.solverType()).isEqualTo(14);
        assertThat(only.blocking()).isNull();
        assertThat(only.description()).isEqualTo("t4：d4");
    }

    private int solverFor(String factKind, String file, String severity) {
        return solverFor(factKind, file, severity, null);
    }

    private int solverFor(String factKind, String file, String severity, String findingType) {
        Map<String, Object> evidence = new HashMap<>();
        if (factKind != null) {
            evidence.put("factKind", factKind);
        }
        if (findingType != null) {
            evidence.put("findingType", findingType);
        }
        evidence.put("actionable", true);
        return AiMigrationProjector.solver(finding("fx", evidence(evidence), file, 1, severity)).type;
    }

    private Map<String, Object> evidence(Map<String, Object> values) {
        return values;
    }

    private FindingView finding(String suffix, Map<String, Object> evidence, String file, int line, String severity) {
        return new FindingView(
                UUID.nameUUIDFromBytes((SCAN_RUN + ":" + suffix).getBytes()),
                UUID.randomUUID(),
                SCAN_RUN,
                UUID.randomUUID(),
                "rule-" + suffix,
                "category-" + suffix,
                severity,
                "标题",
                "原因",
                file,
                line,
                line,
                "sym-" + suffix,
                evidence,
                "建议",
                "fp-" + suffix,
                "DETECTED",
                null);
    }

    @Test
    void normalizesSourceRootAndFilePathBoundariesStatically() {
        assertThat(AiMigrationProjector.normalizeRoot((java.nio.file.Path) null))
                .isEqualTo(AiMigrationProjector.normalizeRoot("  "));
        assertThat(AiMigrationProjector.normalizeRoot("/ws/root/")).isEqualTo("/ws/root");
        assertThat(AiMigrationProjector.filePath("/ws/root", "src/a.c")).isEqualTo("/ws/root/src/a.c");
        assertThat(AiMigrationProjector.filePath("/ws/root", "/abs/a.c")).isEqualTo("/ws/root/abs/a.c");
        assertThat(AiMigrationProjector.filePath("/ws/root", "/ws/root/a.c")).isEqualTo("/ws/root/a.c");
        assertThat(AiMigrationProjector.filePath("/ws/root", "/ws/root")).isEqualTo("/ws/root");
    }

    @Test
    void coversItemConstructorDegenerateAndStaticFileNameNormalization() {
        var degenerate = new AiMigrationProjector.Item("intrinsic", "a.c", "src/a.c", "solver", 1, "desc",
                3, null, "suggestion", "PENDING", "", "id", null, "sym", "mt", "high", true, false, "d",
                java.util.List.of(), "src/a.c", "/app/source");
        assertThat(degenerate.endLine()).isEqualTo(3);
        assertThat(degenerate.sourceFindingIds()).isEmpty();
        assertThat(degenerate.evidence()).isEmpty();
        var inverted = new AiMigrationProjector.Item("intrinsic", "a.c", "src/a.c", "solver", 1, "desc",
                3, 1, "suggestion", "PENDING", "", "id", java.util.List.of(), "sym", "mt", "high", true, false, "d",
                java.util.List.of(), "src/a.c", "/app/source");
        assertThat(inverted.endLine()).isEqualTo(3);
        assertThat(AiMigrationProjector.fileNameOf(null)).isNull();
        assertThat(AiMigrationProjector.fileNameOf("  ")).isNull();
        assertThat(AiMigrationProjector.fileNameOf("a/b/")).isNull();
        assertThat(AiMigrationProjector.fileNameOf("a\\b.c")).isEqualTo("b.c");
    }

    @Test
    void fallsBackToPlainProjectionForInvalidConclusionStatusOnUncertainType() {
        FindingView invalid = finding("u3", evidence(Map.of(
                "scannerFindingId", "finding:ub",
                "factKind", "intrinsic_call",
                "findingType", "x86_intrinsic_reference",
                "actionable", true,
                "archReachability", "unknown",
                "conclusionStatus", "bogus")), "src/u.c", 3, "high");
        var projection = AiMigrationProjector.project(SCAN_RUN, List.of(invalid));
        assertThat(projection.suggestionClass()).hasSize(1);
        assertThat(projection.suggestionClass().getFirst().uncertain()).isFalse();
    }

    @Test
    void projectsEveryFindingExactlyOnceWithoutFilteringOrMerging() {
        List<FindingView> findings = List.of(
                finding("f1", evidence(Map.of("scannerFindingId", "uuid-1", "factKind", "macro_invocation",
                        "actionable", true)), "src/a.c", 3, "high"),
                // 旧 skipped() 规则在这里全部失效：test_asset / inactive / actionable=false / info
                finding("f2", evidence(Map.of("scannerFindingId", "uuid-2", "factKind", "test_asset",
                        "actionable", true)), "tests/b.c", 5, "medium"),
                finding("f3", evidence(Map.of("scannerFindingId", "uuid-3", "factKind", "macro_invocation",
                        "actionable", true, "conclusionStatus", "inactive")), "src/c.c", 7, "high"),
                finding("f4", evidence(Map.of("scannerFindingId", "uuid-4", "factKind", "macro_invocation",
                        "actionable", false)), "src/d.c", 9, "high"),
                finding("f5", evidence(Map.of("scannerFindingId", "uuid-5", "factKind", "macro_invocation")),
                        "src/e.c", 11, "info"),
                // 同 scannerFindingId 两条：一比一不去重（uuid 与 sha256 回退各一）
                finding("f6", evidence(Map.of("scannerFindingId", "uuid-1", "factKind", "macro_invocation",
                        "actionable", true)), "src/a.c", 4, "high"),
                finding("f7", evidence(Map.of("factKind", "macro_invocation", "actionable", true)),
                        "src/f.c", 13, "medium"));

        AiMigrationProjector.Projection projection =
                AiMigrationProjector.projectReportEntries(SCAN_RUN, findings);

        // 7 进 7 出：无过滤、无合并、missing_class 恒空
        assertThat(projection.suggestionClass()).hasSize(7);
        assertThat(projection.suggestionClassCount()).isEqualTo(7);
        assertThat(projection.missingClassCount()).isZero();
        assertThat(projection.missingClass()).isEmpty();
        // id 即 evidence.scannerFindingId（uuid-*），缺失者（f7）回退 finding: 前缀确定性键
        var ids = projection.suggestionClass().stream()
                .map(AiMigrationProjector.Item::id).toList();
        assertThat(ids.subList(0, 6)).containsExactly("uuid-1", "uuid-2", "uuid-3", "uuid-4",
                "uuid-5", "uuid-1");
        assertThat(ids.get(6)).startsWith("finding:");
        // 全部 TODO、sourceFindingIds 恒单元素
        assertThat(projection.suggestionClass()).allSatisfy(item -> {
            assertThat(item.status()).isEqualTo("TODO");
            assertThat(item.sourceFindingIds()).hasSize(1);
        });
    }

    @Test
    void marksNonKbSourceTypesUncertainRegardlessOfEvidence() {
        FindingView dependency = finding("d1", evidence(Map.of("scannerFindingId", "uuid-d",
                "sourceType", "DEPENDENCY_RESULT", "factKind", "macro_invocation", "actionable", true)),
                "lib/x.jar", 1, "medium");
        FindingView memoryOrder = finding("d2", evidence(Map.of("scannerFindingId", "uuid-m",
                "sourceType", "MEMORY_ORDER_FINDING")), "docs/m.md", 1, "low");
        FindingView kb = finding("d3", evidence(Map.of("scannerFindingId", "uuid-k",
                "sourceType", "KB_FINDING", "factKind", "macro_invocation", "actionable", true)),
                "src/k.c", 1, "high");
        FindingView legacyNoSource = finding("d4", evidence(Map.of("scannerFindingId", "uuid-l",
                "factKind", "macro_invocation", "actionable", true)), "src/l.c", 1, "high");

        var projection = AiMigrationProjector.projectReportEntries(SCAN_RUN,
                List.of(dependency, memoryOrder, kb, legacyNoSource));

        assertThat(projection.suggestionClass()).extracting(AiMigrationProjector.Item::uncertain)
                .containsExactly(true, true, false, false);
        // legacy project() 的过滤语义零变化：无白名单类型 + actionable=false 的条目仍被 skipped() 丢弃
        //（生产中 legacy 输入来自 listAllFindingViews，不带 sourceType；合成输入的标记不在此钉住范围）
        FindingView legacyFiltered = finding("lf", evidence(Map.of("scannerFindingId", "uuid-lf",
                "factKind", "macro_invocation", "actionable", false)), "src/lf.c", 1, "high");
        var legacy = AiMigrationProjector.project(SCAN_RUN, List.of(legacyFiltered));
        assertThat(legacy.suggestionClass()).isEmpty();
    }

    @Test
    void keepsNullPathEntriesWithoutFailure() {
        FindingView noPath = finding("np", evidence(Map.of("scannerFindingId", "uuid-np")), null, 1, "high");
        var projection = AiMigrationProjector.projectReportEntries(SCAN_RUN, List.of(noPath));
        assertThat(projection.suggestionClass()).hasSize(1);
        assertThat(projection.suggestionClass().get(0).file()).isNull();
        assertThat(projection.suggestionClass().get(0).filePath()).isNull();
        assertThat(projection.suggestionClass().get(0).fileName()).isNull();
    }
}
