package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.rvport.backend.worker.TaskExecutionContext;
import cn.rvport.backend.task.TaskLogType;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.task.TaskView;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 回写侧（change add-migration-report-loop 任务 2.2/2.4）：
 * 终态事务后逐条目回写、失败运行整批置 FAILED、回写异常不阻塞终态、
 * 兼容路径（无报告输入键的旧运行）不回写。
 */
class MigrationStatusWritebackTests {

    private final AiMigrationRepository repository = mock(AiMigrationRepository.class);
    private final cn.rvport.backend.kb.KbScanRepository kbScanRepository =
            mock(cn.rvport.backend.kb.KbScanRepository.class);
    private final cn.rvport.backend.source.SourceRepository sourceRepository =
            mock(cn.rvport.backend.source.SourceRepository.class);
    private final AiMigrationReportSource reportSource = mock(AiMigrationReportSource.class);
    private final MigrationStatusWriter statusWriter = mock(MigrationStatusWriter.class);
    private final cn.rvport.backend.ai.migration.AiMigrationAgentRuntime agentRuntime =
            mock(cn.rvport.backend.ai.migration.AiMigrationAgentRuntime.class);
    private final cn.rvport.backend.artifact.StoredArtifactService storedArtifactService =
            mock(cn.rvport.backend.artifact.StoredArtifactService.class);
    private final cn.rvport.backend.archive.ArchiveCandidateRegistrar archiveCandidateRegistrar =
            mock(cn.rvport.backend.archive.ArchiveCandidateRegistrar.class);
    private final com.fasterxml.jackson.databind.ObjectMapper mapper =
            new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    private final cn.rvport.backend.report.review.ReportSourceMaterializer fixedSources =
            mock(cn.rvport.backend.report.review.ReportSourceMaterializer.class);

    private final AiMigrationRuntimeService service = new AiMigrationRuntimeService(repository,
            kbScanRepository, sourceRepository, reportSource, statusWriter, agentRuntime,
            storedArtifactService, archiveCandidateRegistrar, mapper, fixedSources);

    private final UUID project = UUID.randomUUID();
    private final UUID runId = UUID.randomUUID();
    private final UUID taskId = UUID.randomUUID();
    private final UUID reportId = UUID.randomUUID();
    private final UUID revision = UUID.randomUUID();
    private final cn.rvport.backend.modelprofile.ModelExecutionSelection selection =
            new cn.rvport.backend.modelprofile.ModelExecutionSelection(UUID.randomUUID(), UUID.randomUUID(),
                    UUID.randomUUID());
    private final TaskExecutionContext context = mock(TaskExecutionContext.class);

    @TempDir
    Path sourceRoot;

    @BeforeEach
    void setup() throws Exception {
        var run = new AiMigrationRunView(runId, project, taskId, UUID.randomUUID(), revision,
                "RUNNING", Map.of(), 2, 2, 0, 0, null, null, null, null, null);
        when(repository.findByTaskId(taskId)).thenReturn(java.util.Optional.of(run));
        when(context.task()).thenReturn(new TaskView(taskId, project, "AI_MIGRATION",
                TaskStatus.RUNNING, 0, null, null, null, null, null, null, 3600, null, null, 0));
        var revisionView = new cn.rvport.backend.source.SourceRevisionView(revision, project,
                cn.rvport.backend.source.SourceRevisionType.ARCHIVE, "v1", null, null, null, null, null,
                sourceRoot.toString(), null, true, null, java.time.OffsetDateTime.now());
        when(sourceRepository.findById(revision)).thenReturn(java.util.Optional.of(revisionView));
        when(fixedSources.prepare(any())).thenAnswer(call->{
            Path root=Files.createTempDirectory(sourceRoot,"fixed-");
            return new cn.rvport.backend.report.review.ReportSourceMaterializer.Materialized(root,root.resolve("source"),"git:fixed");
        });
        when(context.publish(any())).thenAnswer(inv -> ((java.util.function.Supplier<?>) inv.getArgument(0)).get());
        when(context.log(any(), any())).thenReturn(null);
        when(storedArtifactService.storeFile(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new cn.rvport.backend.artifact.StoredArtifactView(
                        UUID.randomUUID(), project, taskId,
                        cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_MIGRATION, runId,
                        "MIGRATION_RESULT", "bucket", "object-key", "application/json", 1L, "sha",
                        Map.of(), java.time.OffsetDateTime.now()));
        Files.createDirectories(sourceRoot.resolve("src"));
        Files.writeString(sourceRoot.resolve("src/a.c"), "int a;\n");
    }

    private AiMigrationInput input(boolean withReport) {
        return withReport
                ? new AiMigrationInput(project, runId, UUID.randomUUID(), revision, reportId, "ctx-hash",
                        selection, Map.of())
                : new AiMigrationInput(project, runId, UUID.randomUUID(), revision, selection, Map.of());
    }

    private AiMigrationProjector.Projection projection() {
        cn.rvport.backend.kb.FindingView first = new cn.rvport.backend.kb.FindingView(UUID.randomUUID(), project,
                UUID.randomUUID(), revision, "rule", "category", "high", "标题", "原因", "src/a.c", 1, 1, "sym",
                Map.of("scannerFindingId", "finding:a", "factKind", "macro_invocation", "actionable", true),
                "建议", "fp", "DETECTED", null);
        cn.rvport.backend.kb.FindingView second = new cn.rvport.backend.kb.FindingView(UUID.randomUUID(), project,
                UUID.randomUUID(), revision, "rule", "category", "high", "标题2", "原因2", "src/a.c", 5, 5, "sym2",
                Map.of("scannerFindingId", "finding:b", "factKind", "macro_invocation", "actionable", true),
                "建议", "fp", "DETECTED", null);
        return AiMigrationProjector.project(UUID.randomUUID(), List.of(first, second));
    }

    private void stubReportItems() {
        java.util.Map<String, Object> original = new java.util.LinkedHashMap<>();
        original.put("filePath", "src/a.c");
        original.put("lineStart", 1);
        original.put("lineEnd", 1);
        original.put("severity", "high");
        original.put("ruleId", "rule");
        original.put("category", "cat");
        original.put("title", "t");
        original.put("description", "d");
        original.put("suggestion", "s");
        original.put("fingerprint", "fp");
        original.put("status", "DETECTED");
        java.util.Map<String, Object> evidence = new java.util.LinkedHashMap<>();
        evidence.put("scannerFindingId", "finding:a");
        evidence.put("factKind", "macro_invocation");
        evidence.put("actionable", true);
        original.put("evidence", evidence);
        java.util.Map<String, Object> originalB = new java.util.LinkedHashMap<>(original);
        originalB.put("filePath", "src/a.c");
        originalB.put("lineStart", 5);
        originalB.put("lineEnd", 5);
        java.util.Map<String, Object> evidenceB = new java.util.LinkedHashMap<>(evidence);
        evidenceB.put("scannerFindingId", "finding:b");
        originalB.put("evidence", evidenceB);
        java.util.function.Function<java.util.Map<String, Object>, java.util.Map<String, Object>> item =
                snapshot -> {
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("origin", "SCANNER");
                    m.put("sourceType", "KB_FINDING");
                    m.put("sourceRefId", UUID.randomUUID().toString());
                    m.put("id", UUID.randomUUID().toString());
                    m.put("relativePath", snapshot.get("filePath"));
                    m.put("startLine", snapshot.get("lineStart"));
                    m.put("endLine", snapshot.get("lineEnd"));
                    m.put("projectId", project.toString());
                    m.put("originalSnapshot", snapshot);
                    return m;
                };
        when(reportSource.requireUnchanged(any(), eq(reportId), any())).thenReturn(
                new AiMigrationReportSource.ReportItems(reportId, "ctx-hash",
                        List.of(item.apply(original), item.apply(originalB))));
    }

    private void stubSuccessfulAgent() throws Exception {
        // 桩以 run(projection, sourceRoot, ...) 的参数为准（argument 0 是 projection）；
        // 回写测试不需要真实 workspace，从投影参数派生 id（身份已是条目 UUID）。
        when(agentRuntime.run(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            var projection = (AiMigrationProjector.Projection) invocation.getArgument(0);
            var ids = projection.suggestionClass().stream().map(AiMigrationProjector.Item::id).toList();
            var entries = new java.util.ArrayList<Map<String, Object>>();
            for (int n = 0; n < ids.size(); n++) {
                entries.add(Map.of("id", ids.get(n), "status", n == 0 ? "DONE" : "NO_WORK_NEEDED"));
            }
            var result = cn.rvport.backend.ai.migration.AiMigrationResultValidator.validate(ids,
                    mapper.readTree(mapper.writeValueAsString(Map.of("entries", entries))));
            return new cn.rvport.backend.ai.migration.AiMigrationAgentRuntime.Executed(result, new byte[0],
                    new byte[0], new byte[0]);
        });
    }

    @Test
    void writesPerEntryStatusesOnSuccessfulRun() throws Exception {
        stubReportItems();
        stubSuccessfulAgent();
        service.migrate(input(true), context);
        @SuppressWarnings("unchecked") var captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(statusWriter).writeStatuses(eq(reportId), eq(runId), captor.capture());
        assertThat(captor.getValue()).hasSize(2);
        // 首条 DONE → MIGRATED，其余 NO_WORK_NEEDED（id 为条目 UUID，从投影派生）
        assertThat(captor.getValue()).extracting("state")
                .containsExactly("MIGRATED", "MIGRATION_NO_WORK");
        verify(statusWriter, never()).writeFailed(any(), any(), anyList());
    }

    @Test
    void marksWholeBatchFailedOnFailedRun() throws Exception {
        stubReportItems();
        when(agentRuntime.run(any(), any(), any(), any(), any()))
                .thenThrow(new java.io.IOException("AI_MIGRATION_AGENT_FAILED"));
        try {
            service.migrate(input(true), context);
        } catch (cn.rvport.backend.task.TaskExecutionException expected) {
            // 翻译后的 AGENT_FAILED
        }
        @SuppressWarnings("unchecked") var captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(statusWriter).writeFailed(eq(reportId), eq(runId), captor.capture());
        assertThat(captor.getValue()).hasSize(2);
    }

    @Test
    void toleratesWritebackExceptionWithoutBlockingTerminalState() throws Exception {
        stubReportItems();
        stubSuccessfulAgent();
        when(statusWriter.writeStatuses(any(), any(), anyList()))
                .thenThrow(new IllegalStateException("report draft locked"));
        // 不抛：终态照常
        service.migrate(input(true), context);
        verify(context).log(eq(TaskLogType.STDERR), org.mockito.ArgumentMatchers.contains(
                "MIGRATION_STATUS_WRITE_FAILED"));
    }

    @Test
    void skipsStatusWritebackForLegacyRunWithoutReportInput() throws Exception {
        // 旧运行：无 reportId → 直读 findings、不回写
        when(kbScanRepository.listAllFindingViews(any())).thenReturn(List.of(
                findingOf("finding:a", 1), findingOf("finding:b", 5)));
        stubSuccessfulAgent();
        service.migrate(input(false), context);
        verify(statusWriter, never()).writeStatuses(any(), any(), anyList());
        verify(statusWriter, never()).writeFailed(any(), any(), anyList());
    }

    @Test
    void projectsAllReportEntriesIncludingEvidenceFilteredKinds() throws Exception {
        stubReportItems();
        // 在既有两条 stub 之外，追加 test_asset 条目（旧 skipped() 规则会丢弃它）
        var extra = new java.util.LinkedHashMap<String, Object>();
        extra.put("filePath", "tests/t.c");
        extra.put("lineStart", 9);
        extra.put("lineEnd", 9);
        extra.put("severity", "low");
        extra.put("ruleId", "rule");
        extra.put("category", "cat");
        extra.put("title", "测试资产");
        extra.put("description", "d");
        extra.put("suggestion", "s");
        extra.put("fingerprint", "fp");
        extra.put("status", "DETECTED");
        extra.put("evidence", Map.of("scannerFindingId", "finding:t",
                "factKind", "test_asset", "actionable", true));
        var extraItem = new java.util.LinkedHashMap<String, Object>();
        extraItem.put("origin", "SCANNER");
        extraItem.put("sourceType", "KB_FINDING");
        extraItem.put("sourceRefId", UUID.randomUUID().toString());
        extraItem.put("id", UUID.randomUUID().toString());
        extraItem.put("relativePath", "tests/t.c");
        extraItem.put("startLine", 9);
        extraItem.put("endLine", 9);
        extraItem.put("projectId", project.toString());
        extraItem.put("originalSnapshot", extra);
        var existing = new java.util.ArrayList<Map<String, Object>>();
        when(reportSource.requireUnchanged(any(), eq(reportId), any())).thenAnswer(inv -> {
            if (existing.isEmpty()) existing.addAll(inv.getArgument(2) == null ? List.of() : List.of());
            return null;
        });
        // 直接覆盖 stub：既有两条 + test_asset 一条
        var reportItems = new java.util.ArrayList<Map<String, Object>>();
        reportItems.add(scannerEntry("src/a.c", 1, "finding:a"));
        reportItems.add(scannerEntry("src/a.c", 5, "finding:b"));
        reportItems.add(extraItem);
        when(reportSource.requireUnchanged(any(), eq(reportId), any()))
                .thenReturn(new AiMigrationReportSource.ReportItems(reportId, "ctx-hash", reportItems));

        stubSuccessfulAgent();
        service.migrate(input(true), context);

        @SuppressWarnings("unchecked") var captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(statusWriter).writeStatuses(eq(reportId), eq(runId), captor.capture());
        // test_asset 条目不再被投影器丢弃：3 条全量回写（条目 UUID 身份）
        assertThat(captor.getValue()).hasSize(3);
    }

    private Map<String, Object> scannerEntry(String filePath, int line, String scannerId) {
        var original = new java.util.LinkedHashMap<String, Object>();
        original.put("filePath", filePath);
        original.put("lineStart", line);
        original.put("lineEnd", line);
        original.put("severity", "high");
        original.put("ruleId", "rule");
        original.put("category", "cat");
        original.put("title", "t");
        original.put("description", "d");
        original.put("suggestion", "s");
        original.put("fingerprint", "fp");
        original.put("status", "DETECTED");
        original.put("evidence", new java.util.LinkedHashMap<>(Map.of(
                "scannerFindingId", scannerId, "factKind", "macro_invocation", "actionable", true)));
        var entry = new java.util.LinkedHashMap<String, Object>();
        entry.put("origin", "SCANNER");
        entry.put("sourceType", "KB_FINDING");
        entry.put("sourceRefId", UUID.randomUUID().toString());
        entry.put("id", UUID.randomUUID().toString());
        entry.put("relativePath", filePath);
        entry.put("startLine", line);
        entry.put("endLine", line);
        entry.put("projectId", project.toString());
        entry.put("originalSnapshot", original);
        return entry;
    }

    private cn.rvport.backend.kb.FindingView findingOf(String scannerId, int line) {
        return new cn.rvport.backend.kb.FindingView(UUID.randomUUID(), project, UUID.randomUUID(), revision,
                "rule", "category", "high", "t", "d", "src/a.c", line, line, "sym",
                Map.of("scannerFindingId", scannerId, "factKind", "macro_invocation", "actionable", true),
                "s", "fp", "DETECTED", null);
    }

    private cn.rvport.backend.kb.FindingView findingOf(AiMigrationProjector.Item item) {
        return new cn.rvport.backend.kb.FindingView(UUID.randomUUID(), project, UUID.randomUUID(), revision,
                "rule", "category", "high", "t", "d", item.file(), item.startLine(), item.endLine(), item.symbol(),
                Map.of("scannerFindingId", item.id(), "factKind", "macro_invocation", "actionable", true),
                "s", "fp", "DETECTED", null);
    }

}
