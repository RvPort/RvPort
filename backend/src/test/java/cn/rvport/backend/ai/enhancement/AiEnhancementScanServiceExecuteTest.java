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
                runtime, bridge, artifacts, dsl, new ObjectMapper(), properties, models(null));
    }

    /** 带模型服务的服务（modelService 为 null 时退化——旧行为分支测试用）。 */
    private AiEnhancementScanService serviceWithModel(cn.rvport.backend.modelprofile.ModelProfileService models,
            AiMigrationExecutorProperties properties) {
        return new AiEnhancementScanService(repository, mock(cn.rvport.backend.task.TaskService.class),
                runtime, bridge, artifacts, dsl, new ObjectMapper(), properties, models);
    }

    private AiEnhancementScanService serviceWithModel(cn.rvport.backend.modelprofile.ModelProfileService models) {
        return serviceWithModel(models, properties(java.nio.file.Path.of("/tmp/enh-test-nonexistent")));
    }

    /** 构造 REPORT_AI_REVIEW 阶段绑定的模型服务桩：完整三要素。 */
    private cn.rvport.backend.modelprofile.ModelProfileService models(Path workspaceRoot) {
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        when(models.resolveAgentForStage(eq(cn.rvport.backend.modelprofile.ModelProfileStage.REPORT_AI_REVIEW), any(UUID.class)))
                .thenReturn(resolved("test-key", "test-model", "http://test.invalid"));
        return models;
    }

    /** 三要素缺一（BASE_URL 空）：独立 mock（不能 spy mock）。 */
    private cn.rvport.backend.modelprofile.ModelProfileService incomplete() {
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        when(models.resolveAgentForStage(eq(cn.rvport.backend.modelprofile.ModelProfileStage.REPORT_AI_REVIEW), any(UUID.class)))
                .thenReturn(resolved("test-key", "test-model", ""));
        return models;
    }

    private cn.rvport.backend.agentruntime.AgentModelRuntimeConfig resolved(String key, String model, String baseUrl) {
        var profileRecord = new cn.rvport.backend.jooq.tables.records.ModelProfilesRecord();
        profileRecord.setId(UUID.randomUUID());
        var runtimeRecord = new cn.rvport.backend.jooq.tables.records.AgentRuntimesRecord();
        runtimeRecord.setId(UUID.randomUUID());
        runtimeRecord.setAgentType("OPENCODE");
        return new cn.rvport.backend.agentruntime.AgentModelRuntimeConfig(runtimeRecord, profileRecord,
                new cn.rvport.backend.codexprovider.CodexProviderResolvedConfig(true, "opencode",
                        cn.rvport.backend.codexprovider.CodexProviderType.OPENAI_COMPATIBLE,
                        baseUrl, model, cn.rvport.backend.codexprovider.CodexProviderWireApi.CHAT,
                        key, 10, 1800));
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
    void executeInjectsModelCredentialsFromStageBinding(@TempDir Path temp) throws Exception {
        // 合同：execute 经 REPORT_AI_REVIEW 阶段绑定解析模型，注入 API_KEY/MODEL/BASE_URL 到执行器容器
        var wsRoot = Files.createDirectory(temp.resolve("ws-model"));
        stubRuntimeWritesEnhanced(Files.createDirectory(temp.resolve("ws-out-model")));
        var service = serviceWithModel(models(wsRoot));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        service.execute(input, context);
        var captor = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(runtime).execute(any(Path.class), any(AiEnhancementScanRuntime.UUIDs.class),
                any(TaskExecutionContext.class), any(), captor.capture());
        @SuppressWarnings("unchecked")
        var env = (Map<String, String>) captor.getValue();
        assertThat(env).containsEntry("API_KEY", "test-key").containsEntry("MODEL", "test-model")
                .containsEntry("BASE_URL", "http://test.invalid");
    }

    @Test
    void executeFailsFastWhenStageModelIncomplete(@TempDir Path temp) throws Exception {
        // 模型三要素缺失（base_url 空）→ 起容器之前业务错误快速失败
        var wsRoot = Files.createDirectory(temp.resolve("ws-nomodel"));
        var service = serviceWithModel(incomplete(), properties(wsRoot));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        assertThatThrownBy(() -> service.execute(input, context))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("AI_ENHANCE_SCAN_MODEL_NOT_CONFIGURED");
        verifyNoInteractions(runtime);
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

    @Test
    void executeRejectsMissingScanResultArtifactRow(@TempDir Path temp) throws Exception {
        // line 185 分支：kb_scan_artifacts 无行 → SCAN_RESULT_MISSING
        var wsRoot = Files.createDirectory(temp.resolve("ws-missing-artifact"));
        when(dsl.fetchOne(contains("kb_scan_artifacts"), any(UUID.class))).thenReturn(null);
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        var service = serviceWith(properties(wsRoot));
        assertThatThrownBy(() -> service.execute(input, context))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .satisfies(ex -> assertThat(((cn.rvport.backend.common.error.ApiException) ex).code())
                        .isEqualTo("AI_ENHANCE_SCAN_SCAN_RESULT_MISSING"));
        verifyNoInteractions(runtime);
    }

    @Test
    void executeUsesNonNullPrefixableSnapshotPath(@TempDir Path temp) throws Exception {
        // line 205 分支：repository_path 指向不存在目录 → 快照 null（技能仅用内嵌 context）
        var wsRoot = Files.createDirectory(temp.resolve("ws-stale-snapshot"));
        var wsRow = mock(org.jooq.Record.class);
        when(dsl.fetchOne(contains("source_workspaces"), any(UUID.class))).thenReturn(wsRow);
        when(wsRow.get("repository_path", String.class)).thenReturn(temp.resolve("gone").toString());
        stubRuntimeWritesEnhanced(Files.createDirectory(temp.resolve("ws-out10")));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, UUID.randomUUID());
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        var service = serviceWith(properties(wsRoot));
        assertThat(service.execute(input, context)).isEqualTo(3);
        verify(runtime).projectInput(any(Path.class), any(byte[].class), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void executeFailsFastWhenStageBindingThrows(@TempDir Path temp) throws Exception {
        // line 168-169 分支：阶段绑定抛 ApiException → MODEL_NOT_CONFIGURED
        var wsRoot = Files.createDirectory(temp.resolve("ws-bindfail"));
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        when(models.resolveAgentForStage(eq(cn.rvport.backend.modelprofile.ModelProfileStage.REPORT_AI_REVIEW), any(UUID.class)))
                .thenThrow(new cn.rvport.backend.common.error.ApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST, "MODEL_ASSIGNMENT_MISSING", "未绑定"));
        var service = serviceWithModel(models, properties(wsRoot));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        assertThatThrownBy(() -> service.execute(input, context))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("AI_ENHANCE_SCAN_MODEL_NOT_CONFIGURED")
                .hasMessageContaining("MODEL_ASSIGNMENT_MISSING");
        verifyNoInteractions(runtime);
    }

    @Test
    void executeFailsFastWhenModelNullAndApiKeyBlank(@TempDir Path temp) throws Exception {
        // line 172 其余分支：model()==null 与 apiKey 空白两个变体（baseUrl 变体已被 incomplete 覆盖）
        var wsRoot = Files.createDirectory(temp.resolve("ws-nullmodel"));
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        when(models.resolveAgentForStage(eq(cn.rvport.backend.modelprofile.ModelProfileStage.REPORT_AI_REVIEW), any(UUID.class)))
                .thenReturn(null);
        var service = serviceWithModel(models, properties(wsRoot));
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        assertThatThrownBy(() -> service.execute(input, context))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("reason=unresolved");
        // apiKey 空白变体
        var models2 = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        when(models2.resolveAgentForStage(eq(cn.rvport.backend.modelprofile.ModelProfileStage.REPORT_AI_REVIEW), any(UUID.class)))
                .thenReturn(resolved(" ", "test-model", "http://test.invalid"));
        var service2 = serviceWithModel(models2, properties(wsRoot));
        assertThatThrownBy(() -> service2.execute(input, context))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("reason=incomplete");
    }

    @Test
    void executePreservesUnprefixedFailureEvenWhenPublishBroken(@TempDir Path temp) throws Exception {
        // line 143 null-message 分支 + line 150 publish 失败吞掉分支：原始失败不被掩盖
        var wsRoot = Files.createDirectory(temp.resolve("ws-broken-publish"));
        when(runtime.execute(any(Path.class), any(AiEnhancementScanRuntime.UUIDs.class), any(TaskExecutionContext.class), any(), any()))
                .thenThrow(new IOException("raw io failure without prefix"));
        // 覆盖 setUp 的直通 stub：publish 抛运行时异常（发布通道已坏）。
        // doThrow 语法：when() 语法会先触发 setUp 的 thenAnswer（其 getArgument(0) 对非 Supplier 实参为 null）。
        doThrow(new RuntimeException("publish channel broken")).when(context).publish(any());
        var input = new AiEnhancementScanInput(UUID.randomUUID(), runId, scanRunId, null);
        when(repository.findRun(runId)).thenReturn(java.util.Optional.of(Map.of("id", runId, "status", "RUNNING")));
        var service = serviceWith(properties(wsRoot));
        assertThatThrownBy(() -> service.execute(input, context))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("raw io failure without prefix");
    }
}
