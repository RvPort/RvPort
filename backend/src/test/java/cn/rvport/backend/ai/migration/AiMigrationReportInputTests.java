package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.report.review.ReviewWorkspaceRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * 输入侧（change add-migration-report-loop 任务 1.4）：
 * 报告条目 → 投影的适配语义（全量/身份对齐/状态不过滤/MANUAL 跳过）
 * 与报告源（无报告/STALE 复检）。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiMigrationReportInputTests {

    @Mock
    private ReviewWorkspaceRepository reviews;

    @Mock
    private cn.rvport.backend.report.review.ReportInputSelectionPolicy policy;

    @InjectMocks
    private AiMigrationReportSource source;

    private final UUID project = UUID.randomUUID();
    private final UUID reportId = UUID.randomUUID();
    private final UUID scanRunId = UUID.randomUUID();
    private final UUID revisionId = UUID.randomUUID();

    @BeforeEach
    void setup() {
        org.mockito.Mockito.when(reviews.currentReport(project)).thenReturn(Optional.of(reportId));
        org.mockito.Mockito.when(policy.identity(project)).thenReturn(
                new cn.rvport.backend.report.review.ReportInputSelectionPolicy.Selection(
                        project, revisionId, "ctx-hash-1", List.of()));
        org.mockito.Mockito.when(reviews.draft(reportId)).thenReturn(Optional.of(new ReviewWorkspaceRepository.Draft(
                reportId, project, revisionId, "ctx-hash-1", "CURRENT", 1, 1, true, null, null)));
        org.mockito.Mockito.when(reviews.migrationReadinessCounts(reportId))
                .thenReturn(new ReviewWorkspaceRepository.MigrationReadinessCounts(4L, 3L, 1L));
        org.mockito.Mockito.when(reviews.migrationItems(reportId)).thenReturn(List.of(
                item("SCANNER", "KB_FINDING", "finding:a", "src/a.c", 3, "high"),
                item("SCANNER", "KB_FINDING", "finding:b", "src/b.h", 7, "low"),
                // TO_FIX 状态的条目：全量投影必须包含（spec：不以复核状态过滤）
                toItemFix("finding:c", "src/c.c", 9, "medium"),
                // MANUAL：带路径，一比一投影
                manualWithPath("人工补充项", "src/m.c", 5)));
    }

    @Test
    void projectsAllEntriesIncludingToFixAndManualOneToOne() {
        var items = source.currentItems(project).orElseThrow();
        var adapted = AiMigrationReportItems.adapt(items.items());

        // setup 中 4 条（3 SCANNER 含 TO_FIX + 1 带路径 MANUAL）全量一比一投影
        assertThat(adapted.findings()).hasSize(4);
        assertThat(adapted.skippedManual()).isEmpty();
        // 身份覆写：每条 scannerFindingId = 条目 id（UUID）
        for (int n = 0; n < adapted.findings().size(); n++) {
            var finding = adapted.findings().get(n);
            assertThat(finding.evidence().get("scannerFindingId"))
                    .isEqualTo(items.items().get(n).get("id"));
        }

        var projection = AiMigrationProjector.project(scanRunId, adapted.findings());
        assertThat(projection.suggestionClass()).hasSize(4);
    }

    @Test
    void adaptDropsExcludedEntriesAndKeepsEverythingElseOneToOne() {
        var adapted = AiMigrationReportItems.adapt(List.of(
                item("SCANNER", "KB_FINDING", "finding:a", "src/a.c", 3, "high"),
                toItemFix("finding:b", "src/b.c", 7, "medium"),
                excluded("finding:c", "src/c.c", 9, "low"),
                manualWithPath("人工带路径", "src/d.c", 11)));

        // EXCLUDED 1 条丢弃；其余 3 条全量一比一（含 TO_FIX 与带路径 MANUAL）
        assertThat(adapted.findings()).hasSize(3);
        assertThat(adapted.skippedManual()).containsExactly("人工排除项");
    }

    @Test
    void adaptOverwritesScannerFindingIdSoSharedStableIdsProduceDistinctEntries() {
        // 两条报告条目共享同一 stable id（快照工厂按 DB UUID 去重后仍可能同 stable_view_id）
        var first = item("SCANNER", "KB_FINDING", "finding:shared", "src/a.c", 3, "high");
        var second = item("SCANNER", "KB_FINDING", "finding:shared", "src/a.c", 8, "medium");
        var adapted = AiMigrationReportItems.adapt(List.of(first, second));

        assertThat(adapted.findings()).hasSize(2);
        var ids = adapted.findings().stream()
                .map(f -> f.evidence().get("scannerFindingId")).toList();
        // 无条件覆写为条目 UUID：两条身份不同、且等于各自条目 id
        assertThat(ids.get(0)).isEqualTo(first.get("id"));
        assertThat(ids.get(1)).isEqualTo(second.get("id"));
        assertThat(ids.get(0)).isNotEqualTo(ids.get(1));
    }

    @Test
    void adaptKeepsManualAndScannerEntriesWithoutPath() {
        // 无路径 MANUAL 与无路径 SCANNER 都保留（agent 侧判 PENDING，spec §2）
        var manualNoPath = manual("人工无路径");
        var scannerNoPath = item("SCANNER", "KB_FINDING", "finding:nopath", null, 5, "high");
        var adapted = AiMigrationReportItems.adapt(List.of(manualNoPath, scannerNoPath));

        assertThat(adapted.findings()).hasSize(2);
        assertThat(adapted.skippedManual()).isEmpty();
        var manualFinding = adapted.findings().get(0);
        assertThat(manualFinding.filePath()).isNull();
        assertThat(manualFinding.evidence().get("scannerFindingId")).isEqualTo(manualNoPath.get("id"));
    }

    @Test
    void adaptInjectsSourceTypeForUncertainMarking() {
        var dependency = scannerItem("DEPENDENCY_RESULT", "src/lib.jar");
        var kb = item("SCANNER", "KB_FINDING", "finding:kb", "src/k.c", 3, "high");
        var adapted = AiMigrationReportItems.adapt(List.of(dependency, kb));

        assertThat(adapted.findings().get(0).evidence().get("sourceType")).isEqualTo("DEPENDENCY_RESULT");
        assertThat(adapted.findings().get(1).evidence().get("sourceType")).isEqualTo("KB_FINDING");
    }

    @Test
    void keepsDeterministicFallbackIdWhenItemIdMissing() {
        // 脏数据防御：条目 id 缺失 → scannerFindingId 覆写为 null → 投影器回退 sha256 确定性键，不崩溃
        var dirty = item("SCANNER", "KB_FINDING", "finding:x", "src/x.c", 3, "high");
        dirty.put("id", null);
        var adapted = AiMigrationReportItems.adapt(List.of(dirty));
        assertThat(adapted.findings()).hasSize(1);
        assertThat(adapted.findings().get(0).evidence().get("scannerFindingId")).isNull();
    }

    @Test
    void eligibilityUsesProjectableCount() {
        var eligible = source.eligible(project).orElseThrow();
        assertThat(eligible.projectableCount()).isEqualTo(3);
        assertThat(eligible.reportId()).isEqualTo(reportId);
        assertThat(eligible.contextHash()).isEqualTo("ctx-hash-1");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"1,1,0", "5,0,5", "8,3,5"})
    void overviewEligibilitySharesManualAndFilteredScannerReadiness(long selected, long projectable, long blocked) {
        org.mockito.Mockito.when(reviews.migrationReadinessCounts(reportId))
                .thenReturn(new ReviewWorkspaceRepository.MigrationReadinessCounts(selected, projectable, blocked));
        var eligible = source.eligible(project).orElseThrow();
        var readiness = source.readiness(project).orElseThrow();
        assertThat(eligible.projectableCount()).isEqualTo(projectable).isEqualTo(readiness.projectableCount());
        assertThat(eligible.reviewRevision()).isEqualTo(readiness.reviewRevision());
        assertThat(eligible.migrationProjectionVersion()).isEqualTo(readiness.migrationProjectionVersion());
        org.mockito.Mockito.verify(reviews, org.mockito.Mockito.never()).migrationItemCount(reportId);
        org.mockito.Mockito.verify(reviews, org.mockito.Mockito.never()).migrationItems(reportId);
        org.mockito.Mockito.verify(policy, org.mockito.Mockito.never()).current(project);
    }

    @Test
    void returnsEmptyWhenNoReport() {
        org.mockito.Mockito.when(reviews.currentReport(project)).thenReturn(Optional.empty());
        assertThat(source.currentItems(project)).isEmpty();
        assertThat(source.eligible(project)).isEmpty();
    }

    @Test
    void recheckRejectsWhenContextHashChanged() {
        var current = source.eligible(project).orElseThrow();
        // 复检时 contextHash 已变化 → STALE（已决事项 3）
        org.mockito.Mockito.when(policy.identity(project))
                .thenReturn(new cn.rvport.backend.report.review.ReportInputSelectionPolicy.Selection(
                        project, revisionId, "ctx-hash-CHANGED", List.of()));
        assertThatThrownBy(() -> source.requireUnchanged(project, current.reportId(), current.contextHash()))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_REPORT_STALE");
    }

    @Test
    void recheckRejectsWhenReportRegenerated() {
        var current = source.eligible(project).orElseThrow();
        UUID regenerated = UUID.randomUUID();
        org.mockito.Mockito.when(reviews.currentReport(project)).thenReturn(Optional.of(regenerated));
        assertThatThrownBy(() -> source.requireUnchanged(project, current.reportId(), current.contextHash()))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_REPORT_STALE");
    }

    @Test
    void recheckPassesWhenContextUnchanged() {
        var current = source.eligible(project).orElseThrow();
        var items = source.requireUnchanged(project, current.reportId(), current.contextHash());
        assertThat(items.reportId()).isEqualTo(reportId);
    }

    @Test
    void readinessAggregatesReportIdentityAndThreeCounts() {
        org.mockito.Mockito.when(reviews.migrationReadinessCounts(reportId))
                .thenReturn(new ReviewWorkspaceRepository.MigrationReadinessCounts(13L, 7L, 6L));
        var readiness = source.readiness(project).orElseThrow();
        assertThat(readiness.reportId()).isEqualTo(reportId);
        assertThat(readiness.contextHash()).isEqualTo("ctx-hash-1");
        assertThat(readiness.selectedCount()).isEqualTo(13L);
        assertThat(readiness.projectableCount()).isEqualTo(7L);
        assertThat(readiness.blockedCount()).isEqualTo(6L);
    }

    @Test
    void readinessEmptyWhenNoReport() {
        org.mockito.Mockito.when(reviews.currentReport(project)).thenReturn(Optional.empty());
        assertThat(source.readiness(project)).isEmpty();
    }

    // ---- 夹具 ----

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"project","source","state","missing"})
    void persistedReportIdentityMustMatchCurrentSelection(String mismatch) {
        org.mockito.Mockito.when(reviews.draft(reportId)).thenReturn(mismatch.equals("missing")?Optional.empty():Optional.of(new ReviewWorkspaceRepository.Draft(
                reportId,mismatch.equals("project")?UUID.randomUUID():project,mismatch.equals("source")?UUID.randomUUID():revisionId,
                "ctx-hash-1",mismatch.equals("state")?"STALE":"CURRENT",1,1,true,null,null)));
        assertThatThrownBy(()->source.currentItems(project)).extracting("code").isEqualTo("AI_MIGRATION_REPORT_STALE");
        org.mockito.Mockito.verify(reviews,org.mockito.Mockito.never()).migrationItems(org.mockito.ArgumentMatchers.any());
    }
    @Test void executionRechecksReportIdAndOptionalContextWithoutLargeDisplayProjection() {
        assertThatThrownBy(()->source.requireUnchanged(project,UUID.randomUUID(),"ctx-hash-1")).extracting("code").isEqualTo("AI_MIGRATION_REPORT_STALE");
        assertThatThrownBy(()->source.requireUnchanged(project,reportId,"other")).extracting("code").isEqualTo("AI_MIGRATION_REPORT_STALE");
        assertThat(source.requireUnchanged(project,reportId,null).items()).hasSize(4);
        source.lock(project);org.mockito.Mockito.verify(reviews).lockProject(project);
        org.mockito.Mockito.when(reviews.currentReport(project)).thenReturn(Optional.empty());
        assertThatThrownBy(()->source.requireUnchanged(project,reportId,null)).extracting("code").isEqualTo("AI_MIGRATION_REPORT_STALE");
    }

    private Map<String, Object> item(String origin, String sourceType, String scannerFindingId,
            String filePath, int line, String severity) {
        Map<String, Object> item = baseItem(origin, sourceType);
        Map<String, Object> original = (Map<String, Object>) item.get("originalSnapshot");
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("scannerFindingId", scannerFindingId);
        evidence.put("factKind", "macro_invocation");
        evidence.put("actionable", true);
        evidence.put("symbol", "sym-" + scannerFindingId);
        original.put("evidence", evidence);
        original.put("filePath", filePath);
        original.put("lineStart", line);
        original.put("lineEnd", line);
        original.put("severity", severity);
        original.put("scanRunId", scanRunId.toString());
        item.put("relativePath", filePath);
        item.put("startLine", line);
        item.put("endLine", line);
        return item;
    }

    /** TO_FIX 复核状态条目：evidence 原样携带 reviewState（透传 agent，不作为过滤条件）。 */
    private Map<String, Object> toItemFix(String scannerFindingId, String filePath, int line, String severity) {
        Map<String, Object> item = item("SCANNER", "KB_FINDING", scannerFindingId, filePath, line, severity);
        item.put("reviewState", "TO_FIX");
        return item;
    }

    /** EXCLUDED 复核状态条目：人工明确排除，一比一语义下唯一被过滤的类别。 */
    private Map<String, Object> excluded(String scannerFindingId, String filePath, int line, String severity) {
        Map<String, Object> item = item("SCANNER", "KB_FINDING", scannerFindingId, filePath, line, severity);
        item.put("reviewState", "EXCLUDED");
        item.put("title", "人工排除项");
        return item;
    }

    /** 带 filePath 的 MANUAL 条目：新语义下一比一投影。 */
    private Map<String, Object> manualWithPath(String title, String filePath, int line) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("origin", "MANUAL");
        item.put("title", title);
        item.put("id", UUID.randomUUID().toString());
        item.put("projectId", project.toString());
        Map<String, Object> original = new LinkedHashMap<>();
        original.put("filePath", filePath);
        original.put("lineStart", line);
        original.put("lineEnd", line);
        original.put("severity", "MEDIUM");
        original.put("description", "人工描述");
        original.put("suggestion", "人工建议");
        original.put("sourceRevisionId", revisionId.toString());
        item.put("originalSnapshot", original);
        return item;
    }

    /** 非 KB 来源的 SCANNER 条目（依赖/内存序等，evidence 形态极简）。 */
    private Map<String, Object> scannerItem(String sourceType, String filePath) {
        Map<String, Object> item = baseItem("SCANNER", sourceType);
        Map<String, Object> original = (Map<String, Object>) item.get("originalSnapshot");
        original.put("filePath", filePath);
        original.put("severity", "MEDIUM");
        original.put("evidence", new LinkedHashMap<String, Object>());
        item.put("relativePath", filePath);
        return item;
    }

    private Map<String, Object> manual(String title) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("origin", "MANUAL");
        item.put("title", title);
        item.put("originalSnapshot", new LinkedHashMap<>());
        return item;
    }

    private Map<String, Object> baseItem(String origin, String sourceType) {
        UUID refId = UUID.randomUUID();
        Map<String, Object> original = new LinkedHashMap<>();
        original.put("ruleId", "rule-1");
        original.put("category", "cat");
        original.put("title", "标题 " + refId);
        original.put("description", "原因");
        original.put("suggestion", "建议");
        original.put("fingerprint", "fp-" + refId);
        original.put("status", "DETECTED");
        original.put("sourceRevisionId", revisionId.toString());
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("origin", origin);
        item.put("sourceType", sourceType);
        item.put("sourceRefId", refId.toString());
        item.put("id", UUID.randomUUID().toString());
        item.put("projectId", project.toString());
        item.put("originalSnapshot", original);
        return item;
    }

    @Test
    void toleratesNonNumericLineNumbersAndMissingFields() {
        UUID ref = UUID.randomUUID();
        var original = new java.util.LinkedHashMap<String, Object>();
        original.put("scanRunId", UUID.randomUUID().toString());
        original.put("sourceRevisionId", UUID.randomUUID().toString());
        original.put("ruleId", "rule"); original.put("category", "c"); original.put("severity", "HIGH");
        original.put("title", "t"); original.put("description", "d"); original.put("filePath", "src/a.c");
        original.put("lineStart", "12"); original.put("lineEnd", "14"); original.put("suggestion", "s");
        original.put("fingerprint", "fp"); original.put("status", "OPEN");
        original.put("evidence", Map.of("scannerFindingId", ref.toString()));
        var candidate = new java.util.LinkedHashMap<String, Object>();
        candidate.put("origin", "SCANNER"); candidate.put("title", "夹具");
        candidate.put("sourceRefId", ref.toString()); candidate.put("projectId", UUID.randomUUID().toString());
        candidate.put("originalSnapshot", original);
        candidate.put("id", ref.toString());
        candidate.put("startLine", "12");
        candidate.put("endLine", "14");
        candidate.put("relativePath", "src/a.c");
        var adapted = AiMigrationReportItems.adapt(List.of(candidate));
        assertThat(adapted.findings()).hasSize(1);
        assertThat(adapted.findings().getFirst().lineStart()).isNull();
        assertThat(adapted.findings().getFirst().lineEnd()).isNull();
    }

    @Test
    void skipsUnusualEntryShapesDefensively() {
        // 可变 Map：origin 缺失走防御跳过；快照非 Map 走容忍路径产出空形态条目
        var noOrigin = new java.util.LinkedHashMap<String, Object>();
        noOrigin.put("title", "无来源");
        noOrigin.put("id", UUID.randomUUID().toString());
        var badSnapshot = new java.util.LinkedHashMap<String, Object>();
        badSnapshot.put("origin", "SCANNER");
        badSnapshot.put("title", "坏快照");
        badSnapshot.put("id", UUID.randomUUID().toString());
        badSnapshot.put("originalSnapshot", "not-a-map");
        var adapted = AiMigrationReportItems.adapt(java.util.List.of(noOrigin, badSnapshot));
        // 一比一语义：仅 origin 防御跳过；坏快照条目以空形态保留（投影器字段级容忍）
        assertThat(adapted.skippedManual()).containsExactly("无来源");
        assertThat(adapted.findings()).hasSize(1);
        assertThat(adapted.findings().getFirst().filePath()).isNull();
    }

    @Test void eligibilityDoesNotLoadEvidenceAndRejectsPersistedStaleReport() {
        assertThat(source.eligible(project)).isPresent();
        org.mockito.Mockito.verify(reviews, org.mockito.Mockito.never()).migrationItems(reportId);
        org.mockito.Mockito.verify(reviews, org.mockito.Mockito.never()).items(reportId);
        org.mockito.Mockito.when(reviews.draft(reportId)).thenReturn(Optional.of(new ReviewWorkspaceRepository.Draft(
                reportId, project, revisionId, "old", "CURRENT", 1, 1, true, null, null)));
        assertThatThrownBy(() -> source.eligible(project)).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_REPORT_STALE");
    }

    @Test void mappingUsesReportItemIdentityAndLocationInsteadOfOriginalFinding() {
        var row = item("SCANNER", "KB_FINDING", "stable", "src/a.c", 3, "high");
        row.put("relativePath", "src/fixed.c"); row.put("startLine", 10); row.put("endLine", 12);
        var finding = AiMigrationReportItems.adapt(List.of(row)).findings().getFirst();
        assertThat(finding.id()).isEqualTo(UUID.fromString(row.get("id").toString()));
        assertThat(finding.id()).isNotEqualTo(UUID.fromString(row.get("sourceRefId").toString()));
        assertThat(finding.filePath()).isEqualTo("src/fixed.c");
        assertThat(finding.lineStart()).isEqualTo(10); assertThat(finding.lineEnd()).isEqualTo(12);
    }

    @Test void invalidScannerIdentitiesAreOverwrittenWithItemIdentity() {
        // 一比一语义：快照里坏身份（空白/非字符串）不再防御跳过，被无条件覆写为条目 UUID
        for (Object identity : List.of("", "  ", 42)) {
            var row = new java.util.LinkedHashMap<String, Object>();
            row.put("origin", "SCANNER");
            row.put("title", "invalid");
            row.put("id", UUID.randomUUID().toString());
            row.put("originalSnapshot", Map.of("evidence", Map.of("scannerFindingId", identity)));
            var findings = AiMigrationReportItems.adapt(List.of(row)).findings();
            assertThat(findings).hasSize(1);
            assertThat(findings.getFirst().evidence().get("scannerFindingId")).isEqualTo(row.get("id"));
        }
    }
}
