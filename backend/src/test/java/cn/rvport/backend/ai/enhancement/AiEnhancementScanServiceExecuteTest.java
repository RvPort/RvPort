package cn.rvport.backend.ai.enhancement;

import cn.rvport.backend.ai.migration.executor.ExecutorContainerResult;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerService;
import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.report.review.ReportEnhancementSuggestion;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiEnhancementScanServiceExecuteTest {

    private final AiEnhancementScanRepository repository = mock(AiEnhancementScanRepository.class);
    private final AiEnhancementScanRuntime runtime = mock(AiEnhancementScanRuntime.class);
    private final cn.rvport.backend.ai.enhancement.ReportEnhancementBridge bridge =
            mock(cn.rvport.backend.ai.enhancement.ReportEnhancementBridge.class);
    private final cn.rvport.backend.artifact.StoredArtifactService artifacts =
            mock(cn.rvport.backend.artifact.StoredArtifactService.class);
    private final DSLContext dsl = mock(DSLContext.class);
    private final TaskExecutionContext context = mock(TaskExecutionContext.class);
    private final UUID runId = UUID.randomUUID();
    private final UUID scanRunId = UUID.randomUUID();
    private final UUID attemptId = UUID.randomUUID();

    private AiEnhancementScanService serviceWith(AiMigrationExecutorProperties properties) {
        return new AiEnhancementScanService(repository, mock(cn.rvport.backend.task.TaskService.class),
                runtime, bridge, artifacts, dsl, new ObjectMapper(), properties);
    }

    private AiMigrationExecutorProperties properties(Path workspaceRoot) {
        return new AiMigrationExecutorProperties("container", "img", "vol",
                java.time.Duration.ofMinutes(10), 1, "url", "master", workspaceRoot.toString(), null,
                workspaceRoot.toString(), workspaceRoot.toString());
    }

    @BeforeEach
    void setUp() throws Exception {
        when(context.attemptId()).thenReturn(attemptId);
        // findRun 返回最小运行行（execute 只读 id/status）
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(
                Map.of("id", runId, "status", "PENDING")));
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(UUID.randomUUID(), UUID.randomUUID(),
                "AI_ENHANCE_SCAN", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, UUID.randomUUID(),
                null, null, null, null, 60, null, null, 0));
        // SCAN_RESULT_JSON artifact 行 + 字节流
        var artifactRow = mock(org.jooq.Record.class);
        var artifactId = UUID.randomUUID();
        when(dsl.fetchOne(contains("kb_scan_artifacts"), any(UUID.class))).thenReturn(artifactRow);
        when(artifactRow.get("stored_artifact_id", UUID.class)).thenReturn(artifactId);
        var resource = mock(org.springframework.core.io.Resource.class);
        when(artifacts.download(artifactId)).thenReturn(
                new cn.rvport.backend.artifact.StoredArtifactResource(null, resource));
        when(resource.getInputStream()).thenReturn(
                new java.io.ByteArrayInputStream("{\"schemaVersion\":\"2.0\"}".getBytes()));
        // 桥接返回
        when(bridge.bridge(any(), anyList())).thenReturn(
                new cn.rvport.backend.ai.enhancement.ReportEnhancementBridge.Bridged(1, 2, 1, List.of()));
        when(bridge.newFindings(any(), anyList())).thenReturn(List.of());
        // publish 直通
        when(context.publish(any())).thenAnswer(c -> ((java.util.function.Supplier<?>) c.getArgument(0)).get());
    }

    @Test
    void executeProjectsRunsBridgesAndMarksSucceeded(@TempDir Path temp) throws Exception {
        var wsRoot = Files.createDirectory(temp.resolve("ws-root"));
        stubRuntimeWritesEnhanced(Files.createDirectory(temp.resolve("ws-out")));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        var service = serviceWith(properties(wsRoot));
        int bridged = service.execute(input, context);
        assertThat(bridged).isEqualTo(3); // removed 1 + keep 2 + inserts 0
        verify(repository).markRunning(runId);
        verify(repository).markFinished(eq(runId), eq("SUCCEEDED"), isNull(), eq(true), isNull());
        verify(bridge).bridge(eq(runId), anyList());
    }

    @Test
    void executeMissingResultMarksFailedAndRethrows(@TempDir Path temp) throws Exception {
        var wsRoot = Files.createDirectory(temp.resolve("ws-root2"));
        // runtime mock：容器成功但不写产物 → runtime.execute 抛 OUTPUT_MISSING
        when(runtime.execute(any(Path.class), any(AiEnhancementScanRuntime.UUIDs.class), any(TaskExecutionContext.class), any(), any()))
                .thenThrow(new IOException("AI_ENHANCE_SCAN_OUTPUT_MISSING"));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        var service = serviceWith(properties(wsRoot));
        assertThatThrownBy(() -> service.execute(input, context))
                .isInstanceOf(IOException.class).hasMessageContaining("OUTPUT_MISSING");
        verify(repository).markRunning(runId);
        verify(repository).markFinished(eq(runId), eq("FAILED"), eq("AI_ENHANCE_SCAN_OUTPUT_MISSING"), eq(false), isNull());
    }

    private void stubRuntimeWritesEnhanced(Path resultDir) throws Exception {
        when(runtime.execute(any(Path.class), any(AiEnhancementScanRuntime.UUIDs.class), any(TaskExecutionContext.class), any(), any()))
                .thenAnswer(invocation -> {
                    var file = resultDir.resolve("scan-result-enhanced.json");
                    Files.writeString(file, "{\"schemaVersion\":\"2.0\"}");
                    return file;
                });
    }

    @Test
    void executeRejectsWhenRunLookupEmpty(@TempDir Path temp) throws Exception {
        var wsRoot = Files.createDirectory(temp.resolve("ws-root3"));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), UUID.randomUUID() /* 不存在的 runId */, scanRunId, null);
        var service = serviceWith(properties(wsRoot));
        assertThatThrownBy(() -> service.execute(input, context))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AI_ENHANCE_SCAN_RUN_LOOKUP_EMPTY");
    }

    @Test
    void executeLocateSourceSnapshotReturnsNullWhenWorkspaceMissing(@TempDir Path temp) throws Exception {
        var wsRoot = Files.createDirectory(temp.resolve("ws-root4"));
        // sourceRevisionId null → locateSourceSnapshot 返回 null（技能仅用内嵌 context）
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        stubRuntimeWritesEnhanced(Files.createDirectory(temp.resolve("ws-out4")));
        var service = serviceWith(properties(wsRoot));
        int bridged = service.execute(input, context);
        assertThat(bridged).isEqualTo(3);
    }

    @Test
    void executeMapsUnprefixedFailureToInternalError(@TempDir Path temp) throws Exception {
        var wsRoot = Files.createDirectory(temp.resolve("ws-root5"));
        when(runtime.execute(any(Path.class), any(AiEnhancementScanRuntime.UUIDs.class), any(TaskExecutionContext.class), any(), any()))
                .thenThrow(new IOException("some unexpected io failure"));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        var service = serviceWith(properties(wsRoot));
        assertThatThrownBy(() -> service.execute(input, context))
                .isInstanceOf(IOException.class);
        verify(repository).markFinished(eq(runId), eq("FAILED"), eq("AI_ENHANCE_SCAN_INTERNAL_ERROR"), eq(false), isNull());
    }

    @Test
    void executeInsertCarriesFindingBodyInAdjustment(@TempDir Path temp) throws Exception {
        var wsRoot = Files.createDirectory(temp.resolve("ws-root6"));
        var insertBody = new ReportEnhancementSuggestion(UUID.randomUUID(),
                cn.rvport.backend.report.review.EnhancementVerdict.INSERT, new java.math.BigDecimal("0.8"),
                "新发现", "new finding", List.of(),
                new ReportEnhancementSuggestion.Adjustment("{\"id\":\"enh-1\"}", null, null, null, null), "PROPOSED");
        when(bridge.newFindings(any(), anyList())).thenReturn(List.of(insertBody));
        stubRuntimeWritesEnhanced(Files.createDirectory(temp.resolve("ws-out7")));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        var service = serviceWith(properties(wsRoot));
        int bridged = service.execute(input, context);
        assertThat(bridged).isEqualTo(4); // removed 1 + keep 2 + insert 1
    }

    @Test
    void executeUsesWorkspaceSnapshotWhenReadyDirectoryPresent(@TempDir Path temp) throws Exception {
        // locateSourceSnapshot：source_workspaces READY 行 + repository_path 指向存在的目录 → 传入快照
        var repoDir = Files.createDirectory(temp.resolve("snapshot"));
        Files.writeString(repoDir.resolve("marker.c"), "int marker;");
        var wsRoot = Files.createDirectory(temp.resolve("ws-root9"));
        var revision = UUID.randomUUID();
        var wsRow = mock(org.jooq.Record.class);
        when(dsl.fetchOne(contains("source_workspaces"), any(UUID.class))).thenReturn(wsRow);
        when(wsRow.get("repository_path", String.class)).thenReturn(repoDir.toString());
        stubRuntimeWritesEnhanced(Files.createDirectory(temp.resolve("ws-out9")));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, revision);
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        var service = serviceWith(properties(wsRoot));
        int bridged = service.execute(input, context);
        assertThat(bridged).isEqualTo(3);
        // 运行时收到含 marker.c 的快照（projectInput 被调用过）
        verify(runtime).projectInput(any(Path.class), any(byte[].class), eq(repoDir));
    }
}
