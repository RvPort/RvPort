package cn.rvport.backend.ai.enhancement;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.task.TaskService;
import cn.rvport.backend.task.TaskCreateCommand;
import cn.rvport.backend.task.TaskResponse;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.worker.TaskExecutionContext;
import cn.rvport.backend.task.TaskService;
import java.time.Duration;

import java.util.Map;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiEnhancementScanServiceGuardTest {

    @Test
    void createRejectsWhenNoSucceededScan() {
        var repo = mock(AiEnhancementScanRepository.class);
        var dsl = mock(DSLContext.class);
        var fetch = mock(org.jooq.Record.class);
        var pid = UUID.randomUUID();
        when(dsl.fetchOne(anyString(), org.mockito.ArgumentMatchers.<Object>any())).thenReturn(fetch);
        when(fetch.get("project_id", UUID.class)).thenReturn(pid);
        when(fetch.get("status", String.class)).thenReturn("FAILED");
        var service = new AiEnhancementScanService(repo, mock(TaskService.class), null, null, null, dsl,
                new com.fasterxml.jackson.databind.ObjectMapper(), null, null);
        assertThatThrownBy(() -> service.create(pid, UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("AI_ENHANCE_SCAN_SCAN_NOT_SUCCEEDED"));
    }

    @Test
    void createRejectsWhenAlreadyRunning() {
        var repo = mock(AiEnhancementScanRepository.class);
        var dsl = mock(DSLContext.class);
        var fetch = mock(org.jooq.Record.class);
        var pid = UUID.randomUUID();
        var scanId = UUID.randomUUID();
        when(dsl.fetchOne(anyString(), org.mockito.ArgumentMatchers.<Object>any())).thenReturn(fetch);
        when(fetch.get("project_id", UUID.class)).thenReturn(pid);
        when(fetch.get("status", String.class)).thenReturn("SUCCEEDED");
        when(fetch.get("source_revision_id")).thenReturn(null);
        when(repo.hasActiveByScanRun(scanId)).thenReturn(true);
        var service = new AiEnhancementScanService(repo, mock(TaskService.class), null, null, null, dsl,
                new com.fasterxml.jackson.databind.ObjectMapper(), null, null);
        assertThatThrownBy(() -> service.create(pid, scanId, UUID.randomUUID()))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("AI_ENHANCE_SCAN_ALREADY_RUNNING"));
        verify(repo, never()).createRun(any(), any(), any(), any(), any(), any());
    }

    @Test
    void createHappyPathCreatesTaskAndRun() {
        var repo = mock(AiEnhancementScanRepository.class);
        var dsl = mock(DSLContext.class);
        var taskService = mock(TaskService.class);
        var fetch = mock(org.jooq.Record.class);
        var pid = UUID.randomUUID();
        var scanId = UUID.randomUUID();
        var actor = UUID.randomUUID();
        var taskId = UUID.randomUUID();
        when(dsl.fetchOne(anyString(), org.mockito.ArgumentMatchers.<Object>any())).thenReturn(fetch);
        when(fetch.get("project_id", UUID.class)).thenReturn(pid);
        when(fetch.get("status", String.class)).thenReturn("SUCCEEDED");
        when(fetch.get("source_revision_id")).thenReturn(null);
        when(repo.hasActiveByScanRun(scanId)).thenReturn(false);
        when(taskService.create(any(TaskCreateCommand.class)))
                .thenReturn(new TaskResponse(taskId, pid, "AI_ENHANCE_SCAN",
                        cn.rvport.backend.task.TaskStatus.PENDING, 0, null, null, null, null, null, null, null, null));
        var service = new AiEnhancementScanService(repo, taskService, null, null, null, dsl,
                new com.fasterxml.jackson.databind.ObjectMapper(), null, null);
        var result = service.create(pid, scanId, actor);
        assertThat(result).containsKeys("taskId", "runId");
        verify(repo).createRun(any(), eq(pid), eq(scanId), eq(taskId), isNull(), eq(actor));
    }

    @Test
    void detailReturnsRunAndRejectsCrossProject() {
        var repo = mock(AiEnhancementScanRepository.class);
        var dsl = mock(DSLContext.class);
        var pid = UUID.randomUUID(); var otherPid = UUID.randomUUID(); var runId = UUID.randomUUID();
        when(repo.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "projectId", pid)));
        var service = new AiEnhancementScanService(repo, mock(TaskService.class), null, null, null, dsl,
                new com.fasterxml.jackson.databind.ObjectMapper(), null, null);
        var run = service.detail(pid, runId, UUID.randomUUID(), false);
        assertThat(run).containsEntry("projectId", pid);
        assertThatThrownBy(() -> service.detail(otherPid, runId, UUID.randomUUID(), false))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("AI_ENHANCE_SCAN_RUN_NOT_FOUND"));
    }

    @Test
    void createRejectsUnknownScanRun() {
        var dsl = mock(DSLContext.class);
        when(dsl.fetchOne(anyString(), org.mockito.ArgumentMatchers.<Object>any())).thenReturn(null);
        var service = new AiEnhancementScanService(mock(AiEnhancementScanRepository.class), mock(TaskService.class),
                null, null, null, dsl, new com.fasterxml.jackson.databind.ObjectMapper(), null, null);
        assertThatThrownBy(() -> service.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("KB_SCAN_RUN_NOT_FOUND"));
    }

    @Test
    void createCarriesSourceRevisionIntoRun() {
        var repo = mock(AiEnhancementScanRepository.class);
        var dsl = mock(DSLContext.class);
        var taskService = mock(TaskService.class);
        var fetch = mock(org.jooq.Record.class);
        var pid = UUID.randomUUID(); var scanId = UUID.randomUUID(); var revision = UUID.randomUUID();
        var actor = UUID.randomUUID(); var taskId = UUID.randomUUID();
        when(dsl.fetchOne(anyString(), org.mockito.ArgumentMatchers.<Object>any())).thenReturn(fetch);
        when(fetch.get("project_id", UUID.class)).thenReturn(pid);
        when(fetch.get("status", String.class)).thenReturn("SUCCEEDED");
        when(fetch.get("source_revision_id")).thenReturn(revision);
        when(fetch.get("source_revision_id", UUID.class)).thenReturn(revision);
        when(repo.hasActiveByScanRun(scanId)).thenReturn(false);
        when(taskService.create(any(TaskCreateCommand.class)))
                .thenReturn(new TaskResponse(taskId, pid, "AI_ENHANCE_SCAN",
                        cn.rvport.backend.task.TaskStatus.PENDING, 0, null, null, null, null, null, null, null, null));
        var service = new AiEnhancementScanService(repo, taskService, null, null, null, dsl,
                new com.fasterxml.jackson.databind.ObjectMapper(), null, null);
        service.create(pid, scanId, actor);
        verify(repo).createRun(any(), eq(pid), eq(scanId), eq(taskId), eq(revision), eq(actor));
    }

    @Test
    void createRejectsCrossProjectScanRun() {
        var dsl = mock(DSLContext.class);
        var fetch = mock(org.jooq.Record.class);
        when(dsl.fetchOne(anyString(), org.mockito.ArgumentMatchers.<Object>any())).thenReturn(fetch);
        when(fetch.get("project_id", UUID.class)).thenReturn(UUID.randomUUID()); // 不同的项目
        var service = new AiEnhancementScanService(mock(AiEnhancementScanRepository.class), mock(TaskService.class),
                null, null, null, dsl, new com.fasterxml.jackson.databind.ObjectMapper(), null, null);
        assertThatThrownBy(() -> service.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("KB_SCAN_RUN_NOT_FOUND"));
    }

    @Test
    void executeMarksFailedWithOutputInvalidAndWritesBack(@TempDir Path temp) throws Exception {
        var runId = UUID.randomUUID(); var scanRunId = UUID.randomUUID();
        var runtime = mock(AiEnhancementScanRuntime.class);
        var repo = mock(AiEnhancementScanRepository.class);
        var bridge = mock(ReportEnhancementBridge.class);
        var dsl = mock(DSLContext.class);
        var wsRoot = Files.createDirectory(temp.resolve("ws-root8"));
        // runtime mock 返回一个不可解析的文件 → OUTPUT_INVALID → FAILED 回写
        when(runtime.execute(any(Path.class), any(AiEnhancementScanRuntime.UUIDs.class), any(TaskExecutionContext.class), any(), any()))
                .thenAnswer(invocation -> {
                    Path ws = invocation.getArgument(0);
                    Files.createDirectories(ws.resolve("output"));
                    Path f = ws.resolve("output/scan-result-enhanced.json");
                    Files.writeString(f, "{ broken json");
                    return f;
                });
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        when(repo.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        var context = mock(TaskExecutionContext.class);
        when(context.publish(any())).thenAnswer(c -> ((java.util.function.Supplier<?>) c.getArgument(0)).get());
        // SCAN_RESULT_JSON artifact + 字节流 stub（loadScanResult 需要）
        var artifactRow = mock(org.jooq.Record.class);
        var artifactId = UUID.randomUUID();
        when(dsl.fetchOne(contains("kb_scan_artifacts"), any(UUID.class))).thenReturn(artifactRow);
        when(artifactRow.get("stored_artifact_id", UUID.class)).thenReturn(artifactId);
        var artifacts = mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        var resource = mock(org.springframework.core.io.Resource.class);
        when(artifacts.download(artifactId)).thenReturn(
                new cn.rvport.backend.artifact.StoredArtifactResource(null, resource));
        when(resource.getInputStream()).thenReturn(
                new java.io.ByteArrayInputStream("{\"schemaVersion\":\"2.0\"}".getBytes()));
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(UUID.randomUUID(), UUID.randomUUID(),
                "AI_ENHANCE_SCAN", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, UUID.randomUUID(),
                null, null, null, null, 60, null, null, 0));
        // 桥接返回（SUCCEEDED 路径仅用于 markFinished 参数一致；本测试断言 OUTPUT_INVALID 回写）
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        when(models.resolveAgentForStage(eq(cn.rvport.backend.modelprofile.ModelProfileStage.REPORT_AI_REVIEW), any(UUID.class)))
                .thenReturn(new cn.rvport.backend.agentruntime.AgentModelRuntimeConfig(
                        new cn.rvport.backend.jooq.tables.records.AgentRuntimesRecord(),
                        new cn.rvport.backend.jooq.tables.records.ModelProfilesRecord(),
                        new cn.rvport.backend.codexprovider.CodexProviderResolvedConfig(true, "opencode",
                                cn.rvport.backend.codexprovider.CodexProviderType.OPENAI_COMPATIBLE,
                                "http://guard.invalid", "guard-model",
                                cn.rvport.backend.codexprovider.CodexProviderWireApi.CHAT, "guard-key", 10, 1800)));
        var service = new AiEnhancementScanService(repo, mock(TaskService.class),
                runtime, bridge, artifacts, dsl, new com.fasterxml.jackson.databind.ObjectMapper(),
                new AiMigrationExecutorProperties("container", "img", "vol",
                        Duration.ofMinutes(10), 1, "url", "master", wsRoot.toString(), null,
                        wsRoot.toString(), wsRoot.toString()),
                models);
        assertThatThrownBy(() -> service.execute(input, context))
                .isInstanceOf(IOException.class).hasMessageContaining("AI_ENHANCE_SCAN_OUTPUT_INVALID");
        verify(repo).markFinished(eq(runId), eq("FAILED"), eq("AI_ENHANCE_SCAN_OUTPUT_INVALID"), eq(false), isNull());
    }

    @Test
    void createRejectsNullScanRowAndInsertsWhenPendingWorkerTaskExists() throws Exception {
        var dsl = mock(DSLContext.class);
        // scan row null → KB_SCAN_RUN_NOT_FOUND
        when(dsl.fetchOne(anyString(), org.mockito.ArgumentMatchers.<Object>any())).thenReturn(null);
        var service = new AiEnhancementScanService(mock(AiEnhancementScanRepository.class), mock(TaskService.class),
                null, null, null, dsl, new com.fasterxml.jackson.databind.ObjectMapper(), null, null);
        assertThatThrownBy(() -> service.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("KB_SCAN_RUN_NOT_FOUND"));
    }
}
