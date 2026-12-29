package cn.rvport.backend.report.review;

import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerResult;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerService;
import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 执行器改道运行时残余合同的收口测试：Budget 校验真值表、凭据空值回退、骨架加载分支。 */
class ReportAiReviewRuntimeExecutorCoverageTests {

    private final UUID projectId = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final UUID attemptId = UUID.randomUUID();

    // --- ReportAiBudget 构造器校验真值表（原 5 参构造器测试随沙箱链删除，此处收口） ---

    @Test
    void budgetRejectsEveryOutOfRangeBound() {
        // 参数序：maxBatchItems, maxIndexPageBytes, maxReadBytes, maxTotalItems,
        //        maxWorkspaceBytes, maxBatchOutputBytes, maxActiveSeconds
        // 每个边界参数越界（<下限 / >上限 / workspace<=output / workspace>1G）
        for (var c : new long[][]{
                new long[]{0, 65536, 65536, 100, 1L << 20, 1024, 60},        // maxBatchItems < 1
                new long[]{10001, 65536, 65536, 100, 1L << 20, 1024, 60},    // maxBatchItems > 10000
                new long[]{4, 4095, 65536, 100, 1L << 20, 1024, 60},         // maxIndexPageBytes < 4096
                new long[]{4, 65537, 65536, 100, 1L << 20, 1024, 60},        // maxIndexPageBytes > 65536
                new long[]{4, 65536, 4095, 100, 1L << 20, 1024, 60},         // maxReadBytes < 4096
                new long[]{4, 65536, 65537, 100, 1L << 20, 1024, 60},        // maxReadBytes > 65536
                new long[]{4, 65536, 65536, 0, 1L << 20, 1024, 60},          // maxTotalItems < 1
                new long[]{4, 65536, 65536, 10001, 1L << 20, 1024, 60},      // maxTotalItems > 10000
                new long[]{4, 65536, 65536, 100, 1L << 20, 0, 60},           // maxBatchOutputBytes < 1
                new long[]{4, 65536, 65536, 100, 1L << 30, 1L << 30, 60},    // output == workspace
                new long[]{4, 65536, 65536, 100, 1024, 2048, 60},            // workspace <= output
                new long[]{4, 65536, 65536, 100, (1L << 30) + 1, 1024, 60},  // workspace > 1G
                new long[]{4, 65536, 65536, 100, 1L << 20, 1024, 0},         // maxActiveSeconds < 1
                new long[]{4, 65536, 65536, 100, 1L << 20, 1024, 7201}}) {   // maxActiveSeconds > 7200
            assertThatThrownBy(() -> new ReportAiBudget((int) c[0], (int) c[1], (int) c[2],
                            (int) c[3], c[4], c[5], (int) c[6],true,1048576))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("REPORT_AI_BUDGET_INVALID");
        }
        // 合法边界（每参数恰好触上/下限）全部通过
        assertThat(ReportAiBudget.defaults().maxBatchOutputBytes()).isEqualTo(256L << 20);
        assertThat(new ReportAiBudget(1, 4096, 4096, 1, 4097, 1, 1,true,0)).isNotNull();
        assertThat(new ReportAiBudget(10000, 65536, 65536, 10000, 1L << 30, (1L << 30)-1, 7200,false,1048576)).isNotNull();
        assertThatThrownBy(()->new ReportAiBudget(1,4096,4096,1,4097,1,1,true,-1))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("REPORT_AI_BUDGET_INVALID");
    }

    // --- runViaExecutor 凭据空值回退三元（config.model() 字段为 null 时环境仍可组装） ---

    private ReviewItemSnapshot scannerItem(String findingId) {
        var v2 = """
            {"id":"%s","fact":{"kind":"intrinsic_call","matchedText":"x",
              "primaryLocation":{"path":"src/a.c","span":{"start":{"line":2},"end":{"line":6}}}},
             "conclusion":{"severity":"high","actionable":true,"blocking":true,
              "archReachability":"selected","status":"complete","reason":"r","suggestion":"s"},
             "occurrences":[],"evidenceChain":{"primaryPath":[],"steps":[],"edges":[],"breaks":[]}}
            """.formatted(findingId);
        try {
            var snapshot = new ObjectMapper().readValue(
                    "{\"riskLevel\":\"HIGH\",\"evidence\":{\"finding\":" + v2 + "}}",
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {});
            return new ReviewItemSnapshot(UUID.randomUUID(), "SCANNER", "KB_FINDING", UUID.randomUUID(),
                    UUID.randomUUID(), "i", "e", snapshot, "标题", "Title", "key", "src/a.c", 2, 1, 6, null,
                    "hash", null, null, new ReviewDecision(ReviewState.PENDING_REVIEW, null, null), null,
                    Map.of(), UUID.randomUUID());
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    private cn.rvport.backend.agentruntime.AgentModelRuntimeConfig configWith(
            String apiKey, String model, String baseUrl) {
        var profileRecord = new cn.rvport.backend.jooq.tables.records.ModelProfilesRecord();
        profileRecord.setId(UUID.randomUUID());
        var runtimeRecord = new cn.rvport.backend.jooq.tables.records.AgentRuntimesRecord();
        runtimeRecord.setId(UUID.randomUUID()); runtimeRecord.setAgentType("OPENCODE");
        return new cn.rvport.backend.agentruntime.AgentModelRuntimeConfig(runtimeRecord, profileRecord,
                new cn.rvport.backend.codexprovider.CodexProviderResolvedConfig(true, "opencode",
                        cn.rvport.backend.codexprovider.CodexProviderType.OPENAI_COMPATIBLE,
                        baseUrl, model, cn.rvport.backend.codexprovider.CodexProviderWireApi.CHAT,
                        apiKey, 10, 1800));
    }

    @Test
    void nullCredentialFieldsFallBackToEmptyEnvValues(@TempDir Path temp) throws Exception {
        // line 104-106 三元 true 分支：凭据字段为 null → 环境注入空串（entrypoint 侧快速失败）
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        var artifacts = mock(StoredArtifactService.class);
        var context = mock(TaskExecutionContext.class);
        var executorRuntime = mock(cn.rvport.backend.ai.enhancement.AiEnhancementScanRuntime.class);
        var properties = new AiMigrationExecutorProperties("container", "img", "vol",
                java.time.Duration.ofMinutes(10), 1, "url", "master", temp.toString(), null,
                temp.toString(), temp.toString());
        when(context.attemptId()).thenReturn(attemptId);
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(UUID.randomUUID(), projectId,
                "REPORT_GENERATE", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 60, null, null, 0));
        when(models.resolveExecution(eq(actor), eq(projectId), any(), any()))
                .thenReturn(configWith(null, null, null));
        var emptyBase = new ObjectMapper().readTree(
                "{\"schemaVersion\":\"2.0\",\"scan\":{},\"project\":{},\"diagnostics\":[],\"findings\":[]}");
        var dsl = mock(org.jooq.DSLContext.class);
        var row = mock(org.jooq.Record.class);
        var artifactId = UUID.randomUUID();
        when(dsl.fetchOne(contains("kb_scan_artifacts"), any(UUID.class))).thenReturn(row);
        when(row.get("stored_artifact_id", UUID.class)).thenReturn(artifactId);
        var resource = mock(org.springframework.core.io.Resource.class);
        when(artifacts.download(artifactId)).thenReturn(
                new cn.rvport.backend.artifact.StoredArtifactResource(null, resource));
        when(resource.getInputStream()).thenReturn(new java.io.ByteArrayInputStream(
                emptyBase.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var envCaptor = org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        when(executorRuntime.execute(any(Path.class), any(cn.rvport.backend.ai.enhancement.AiEnhancementScanRuntime.UUIDs.class),
                any(TaskExecutionContext.class), any(), envCaptor.capture())).thenAnswer(invocation -> {
            Path ws = invocation.getArgument(0);
            Files.createDirectories(ws.resolve("output"));
            Path f = ws.resolve("output/scan-result-enhanced.json");
            Files.writeString(f, "{\"schemaVersion\":\"2.0\",\"findings\":[{\"id\":\"f-1\",\"extensions\":{\"org.rvport.kb-scanner.enhance-review\":{\"verdict\":\"uncertain\",\"note\":\"not enough evidence\"}}},{\"id\":\"f-2\",\"extensions\":{\"org.rvport.kb-scanner.enhance-review\":{\"verdict\":\"uncertain\",\"note\":\"not enough evidence\"}}}],\"diagnostics\":[]}");
            return f;
        });
        var runtime = new ReportAiReviewRuntime(models, artifacts, new ObjectMapper(), dsl);
        runtime.setExecutorRuntime(executorRuntime, properties);
        var revision=UUID.randomUUID();
        var manifest = new ReportReviewManifest(projectId, revision, "ctx",
                cn.rvport.backend.report.review.ReportMode.AI_ENHANCED, null,
                new ReportSourceSnapshotService.Manifest(revision, "digest", java.util.List.of(), null),
                java.util.List.of(scannerItem("f-1")), null, null);
        var selection = new cn.rvport.backend.modelprofile.ModelExecutionSelection(actor, UUID.randomUUID(), UUID.randomUUID());
        runtime.run(manifest, selection, context);
        @SuppressWarnings("unchecked")
        var env = (java.util.Map<String, String>) envCaptor.getValue();
        assertThat(env).containsEntry("API_KEY", "").containsEntry("MODEL", "").containsEntry("BASE_URL", "");
        verify(context, atLeastOnce()).log(eq(cn.rvport.backend.task.TaskLogType.STDOUT), anyString());
    }

    @Test
    void loadBaseScanResultContinuesOnRowMissAndDownloadFailure(@TempDir Path temp) throws Exception {
        // DSL 路径分支：无 artifact 行 continue；下载 IOException 告警继续；均不阻断执行器链
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        var artifacts = mock(StoredArtifactService.class);
        var context = mock(TaskExecutionContext.class);
        var executorRuntime = mock(cn.rvport.backend.ai.enhancement.AiEnhancementScanRuntime.class);
        var properties = new AiMigrationExecutorProperties("container", "img", "vol",
                java.time.Duration.ofMinutes(10), 1, "url", "master", temp.toString(), null,
                temp.toString(), temp.toString());
        when(context.attemptId()).thenReturn(attemptId);
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(UUID.randomUUID(), projectId,
                "REPORT_GENERATE", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 60, null, null, 0));
        when(models.resolveExecution(eq(actor), eq(projectId), any(), any()))
                .thenReturn(configWith("k", "m", "http://v"));
        var dsl = mock(org.jooq.DSLContext.class);
        // 第一个条目：行存在但下载流抛 IOException（getInputStream 是受检异常来源）；后续条目：无行 → null 骨架
        var row = mock(org.jooq.Record.class);
        var artifactId = UUID.randomUUID();
        when(dsl.fetchOne(contains("kb_scan_artifacts"), any(UUID.class))).thenReturn(row, (org.jooq.Record) null);
        when(row.get("stored_artifact_id", UUID.class)).thenReturn(artifactId);
        var brokenResource = mock(org.springframework.core.io.Resource.class);
        when(artifacts.download(artifactId)).thenReturn(
                new cn.rvport.backend.artifact.StoredArtifactResource(null, brokenResource));
        when(brokenResource.getInputStream()).thenThrow(new java.io.IOException("storage gone"));
        when(executorRuntime.execute(any(Path.class), any(cn.rvport.backend.ai.enhancement.AiEnhancementScanRuntime.UUIDs.class),
                any(TaskExecutionContext.class), any(), anyMap())).thenAnswer(invocation -> {
            Path ws = invocation.getArgument(0);
            Files.createDirectories(ws.resolve("output"));
            Path f = ws.resolve("output/scan-result-enhanced.json");
            Files.writeString(f, "{\"schemaVersion\":\"2.0\",\"findings\":[{\"id\":\"f-1\",\"extensions\":{\"org.rvport.kb-scanner.enhance-review\":{\"verdict\":\"uncertain\",\"note\":\"not enough evidence\"}}},{\"id\":\"f-2\",\"extensions\":{\"org.rvport.kb-scanner.enhance-review\":{\"verdict\":\"uncertain\",\"note\":\"not enough evidence\"}}}],\"diagnostics\":[]}");
            return f;
        });
        var runtime = new ReportAiReviewRuntime(models, artifacts, new ObjectMapper(), dsl);
        runtime.setExecutorRuntime(executorRuntime, properties);
        var revision=UUID.randomUUID();
        var manifest = new ReportReviewManifest(projectId, revision, "ctx",
                cn.rvport.backend.report.review.ReportMode.AI_ENHANCED, null,
                new ReportSourceSnapshotService.Manifest(revision, "digest", java.util.List.of(), null),
                java.util.List.of(scannerItem("f-1"), scannerItem("f-2")), null, null);
        var selection = new cn.rvport.backend.modelprofile.ModelExecutionSelection(actor, UUID.randomUUID(), UUID.randomUUID());
        var reviewed = runtime.run(manifest, selection, context);
        // 骨架加载失败时仍要求模型逐项返回明确复核结果。
        assertThat(reviewed.results()).hasSize(2).allSatisfy(r ->
                assertThat(r.verdict()).isEqualTo(AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE));
        verify(context, atLeastOnce()).log(eq(cn.rvport.backend.task.TaskLogType.STDERR), anyString());
    }
}
