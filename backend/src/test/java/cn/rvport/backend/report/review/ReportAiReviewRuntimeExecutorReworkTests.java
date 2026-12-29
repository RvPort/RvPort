package cn.rvport.backend.report.review;

import cn.rvport.backend.ai.enhancement.AiEnhancementScanRuntime;
import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.report.review.ReportMode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** AI_ENHANCED 执行器改道（runViaExecutor）：投影→执行器→翻译回 Reviewed。 */
class ReportAiReviewRuntimeExecutorReworkTests {

    private final UUID projectId = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final UUID attemptId = UUID.randomUUID();

    private ReviewItemSnapshot scannerItem(String findingId) {
        var v2 = """
            {"id":"%s","fact":{"kind":"intrinsic_call","matchedText":"x",
              "primaryLocation":{"path":"src/a.c","span":{"start":{"line":2},"end":{"line":6}}}},
             "conclusion":{"severity":"high","actionable":true,"blocking":true,
              "archReachability":"selected","status":"complete","reason":"r","suggestion":"s"},
             "occurrences":[],"evidenceChain":{"primaryPath":[],"steps":[],"edges":[],"breaks":[]}}
            """.formatted(findingId);
        try {
            var snapshot = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                    "{\"riskLevel\":\"HIGH\",\"evidence\":{\"finding\":" + v2 + "}}",
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            return new ReviewItemSnapshot(UUID.randomUUID(), "SCANNER", "KB_FINDING", UUID.randomUUID(),
                    UUID.randomUUID(), "i", "e", snapshot, "标题", "Title", "key", "src/a.c", 2, 1, 6, null,
                    "hash", null, null, new ReviewDecision(ReviewState.PENDING_REVIEW, null, null), null,
                    Map.of(), UUID.randomUUID());
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    @Test
    void aiEnhancedRoutesThroughExecutorAndTranslates(@TempDir Path temp) throws Exception {
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        var artifacts = mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        var context = mock(cn.rvport.backend.worker.TaskExecutionContext.class);
        var executorRuntime = mock(AiEnhancementScanRuntime.class);
        var properties = new AiMigrationExecutorProperties("container", "img", "vol",
                java.time.Duration.ofMinutes(10), 1, "url", "master", temp.toString(), null,
                temp.toString(), temp.toString());
        when(context.attemptId()).thenReturn(attemptId);
        var taskView = new cn.rvport.backend.task.TaskView(UUID.randomUUID(), projectId,
                "REPORT_GENERATE", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 60, null, null, 0);
        when(context.task()).thenReturn(taskView);
        var resolved = resolvedConfig();
        when(models.resolveExecution(eq(actor), eq(projectId), any(), any())).thenReturn(resolved);
        var enhancedFile = temp.resolve("enhanced.json");
        Files.writeString(enhancedFile, """
            {"schemaVersion":"2.0","findings":[
              {"id":"f-1","fact":{},"conclusion":{},
               "extensions":{"org.rvport.kb-scanner.enhance-review":{"verdict":"not_needed",
                "reason_category":"inactive_branch","evidence":[
                 {"source":"fact.primaryLocation","lines":"2-6","quote":"#ifdef","reading":"守卫"}]}}}
            ],"diagnostics":[]}
            """);
        when(executorRuntime.execute(any(Path.class), any(AiEnhancementScanRuntime.UUIDs.class),
                any(cn.rvport.backend.worker.TaskExecutionContext.class), any(), anyMap()))
                .thenReturn(enhancedFile);

        var runtime = new ReportAiReviewRuntime(models, artifacts, new ObjectMapper());
        runtime.setExecutorRuntime(executorRuntime, properties);

        var manifest = manifest(ReportMode.AI_ENHANCED);
        var reviewed = runtime.run(manifest, selection(actor, projectId), context);

        assertThat(reviewed.results()).hasSize(1);
        assertThat(reviewed.results().get(0).verdict().name()).isEqualTo("SUSPECTED_FALSE_POSITIVE");
        assertThat(reviewed.enhancements()).hasSize(1);
        assertThat(reviewed.enhancements().get(0).verdict()).isEqualTo(EnhancementVerdict.REMOVE);
    }

    @Test
    void hostWorkspacePrefixReplacedWhenHostRootDiffers(@TempDir Path temp) throws Exception {
        // hostWorkspace 分支：workspaceRoot ≠ workspaceHostRoot 时，传给执行器的路径已替换前缀
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        var artifacts = mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        var context = mock(cn.rvport.backend.worker.TaskExecutionContext.class);
        var executorRuntime = mock(AiEnhancementScanRuntime.class);
        var workerRoot = Files.createDirectory(temp.resolve("worker-root"));
        var hostRoot = Files.createDirectory(temp.resolve("host-root"));
        var properties = new AiMigrationExecutorProperties("container", "img", "vol",
                java.time.Duration.ofMinutes(10), 1, "url", "master", workerRoot.toString(), null,
                workerRoot.toString(), hostRoot.toString());
        when(context.attemptId()).thenReturn(attemptId);
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(UUID.randomUUID(), projectId,
                "REPORT_GENERATE", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 60, null, null, 0));
        when(models.resolveExecution(eq(actor), eq(projectId), any(), any())).thenReturn(resolvedConfig());
        var enhancedFile = Files.createDirectory(temp.resolve("out")).resolve("enhanced.json");
        Files.writeString(enhancedFile, "{\"schemaVersion\":\"2.0\",\"findings\":[{\"id\":\"f-1\",\"extensions\":{\"org.rvport.kb-scanner.enhance-review\":{\"verdict\":\"uncertain\",\"note\":\"not enough evidence\"}}}],\"diagnostics\":[]}");
        var workspaceCaptor = org.mockito.ArgumentCaptor.forClass(Path.class);
        var hostCaptor = org.mockito.ArgumentCaptor.forClass(Path.class);
        when(executorRuntime.execute(workspaceCaptor.capture(), any(AiEnhancementScanRuntime.UUIDs.class),
                any(cn.rvport.backend.worker.TaskExecutionContext.class), any(), anyMap()))
                .thenAnswer(invocation -> enhancedFile);
        var runtime = new ReportAiReviewRuntime(models, artifacts, new ObjectMapper());
        runtime.setExecutorRuntime(executorRuntime, properties);
        runtime.run(manifest(ReportMode.AI_ENHANCED), selection(actor, projectId), context);
        // 先在 Worker 内准备，再由执行器按宿主映射替换前缀。
        assertThat(workspaceCaptor.getValue().toString()).startsWith(workerRoot.toString());
    }

    @Test
    void standardModeNeverTouchesExecutor(@TempDir Path temp) throws Exception {
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        var artifacts = mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        var context = mock(cn.rvport.backend.worker.TaskExecutionContext.class);
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(UUID.randomUUID(), projectId,
                "REPORT_GENERATE", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, UUID.randomUUID(),
                null, null, null, null, 60, null, null, 0));
        var executorRuntime = mock(AiEnhancementScanRuntime.class);
        var properties = new AiMigrationExecutorProperties("container", "img", "vol",
                java.time.Duration.ofMinutes(10), 1, "url", "master", temp.toString(), null,
                temp.toString(), temp.toString());
        var runtime = new ReportAiReviewRuntime(models, artifacts, new ObjectMapper());
        runtime.setExecutorRuntime(executorRuntime, properties);
        var manifest = manifest(ReportMode.STANDARD);
        var reviewed = runtime.run(manifest, null, context);
        assertThat(reviewed.summary()).containsEntry("execution", "STANDARD");
        verifyNoInteractions(executorRuntime);
    }

    @Test
    void mixedInputsOnlyProjectKbAndUseTheFrozenSource(@TempDir Path temp) throws Exception {
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        var artifacts = mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        var context = mock(cn.rvport.backend.worker.TaskExecutionContext.class);
        var executor = mock(AiEnhancementScanRuntime.class);
        var dsl = mock(org.jooq.DSLContext.class);
        var runtime = new ReportAiReviewRuntime(models, artifacts, mapper(), dsl,
                new ReportSourcePreparation(artifacts,mock(cn.rvport.backend.source.SourceRepository.class),null,mapper()),
                ReportAiBudget.defaults());
        runtime.setExecutorRuntime(executor, new AiMigrationExecutorProperties("container", "img", "vol",
                java.time.Duration.ofMinutes(10), 1, "url", "master", temp.toString(), null,
                temp.toString(), temp.toString()));
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(UUID.randomUUID(), projectId,
                "REPORT_GENERATE", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 60, null, null, 0));
        when(models.resolveExecution(eq(actor), eq(projectId), any(), any())).thenReturn(resolvedConfig());
        var source = UUID.randomUUID();
        var artifact = UUID.randomUUID();
        String key=SourceSelection.hash("src/a.c".getBytes());
        String hash=SourceSelection.hash("int frozen;".getBytes());
        var snapshot = new ReportSourceSnapshotService.Manifest(source, "digest", List.of(
                new ReportSourceSnapshotService.File(key, "src/a.c", hash, 1, artifact, true, null),
                new ReportSourceSnapshotService.File(SourceSelection.hash("test/divlu_fuzz_inputs/seed0".getBytes()), "test/divlu_fuzz_inputs/seed0", null, null, null, false, "INVALID_UTF8")), null);
        var manual = new ReviewItemSnapshot(UUID.randomUUID(), "MANUAL", "MANUAL", null, null,
                "manual", "hash", Map.of(), "title", "title", "k", "src/a.c", 1, 1, 1, 1,
                "digest", null, Map.of(), null, null, Map.of(), actor);
        var other = new ReviewItemSnapshot(UUID.randomUUID(), "SCANNER", "DEPENDENCY", UUID.randomUUID(), null,
                "dependency", "hash", Map.of(), "title", "title", "k", "src/a.c", 1, 1, 1, 1,
                "digest", null, null, null, null, Map.of(), actor);
        var noRun = new ReviewItemSnapshot(UUID.randomUUID(), "SCANNER", "KB_FINDING", null, null,
                "missing", "hash", Map.of("evidence", Map.of("finding", Map.of("id", 2))),
                "title", "title", "k", "src/a.c", 1, 1, 1, 1, "digest", null, null, null, null, Map.of(), actor);
        var noInput = new ReportReviewManifest(projectId, source, "ctx", ReportMode.AI_ENHANCED, null,
                snapshot, List.of(manual, other, noRun), null, null);
        assertThat(runtime.run(noInput, selection(actor, projectId), context).summary()).containsEntry("execution", "NOT_REQUIRED");
        verifyNoInteractions(executor, artifacts, dsl);

        var kb = scannerItem("finding-1");
        var mixed = new ReportReviewManifest(projectId, source, "ctx", ReportMode.AI_ENHANCED, null,
                snapshot, List.of(manual, other, kb), null, null);
        var view=new cn.rvport.backend.artifact.StoredArtifactView(artifact,projectId,null,
                cn.rvport.backend.artifact.StoredArtifactOwnerType.SOURCE_REVISION,UUID.randomUUID(),"SOURCE_"+key,
                "bucket","object","text/plain",11,hash,Map.of("sourceRevisionId",source,"fileKey",key,"contentHash",hash),null);
        when(artifacts.openReportSource(artifact)).thenReturn(new cn.rvport.backend.artifact.StoredArtifactResource(view,
                new org.springframework.core.io.ByteArrayResource("int frozen;".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        when(executor.execute(any(Path.class), any(AiEnhancementScanRuntime.UUIDs.class), eq(context), any(), anyMap()))
                .thenAnswer(invocation -> {
                    Path ws = invocation.getArgument(0);
                    assertThat(Files.readString(ws.resolve("source/src/a.c"))).isEqualTo("int frozen;");
                    assertThat(ws.resolve("source/test/divlu_fuzz_inputs/seed0")).doesNotExist();
                    assertThat(mapper().readTree(ws.resolve("input/source-metadata.json").toFile()).at("/counts/skipped").asInt()).isOne();
                    var input = mapper().readTree(ws.resolve("input/scan-result.json").toFile());
                    assertThat(input.path("findings").size()).isOne();
                    assertThat(input.at("/findings/0/id").asText()).isEqualTo("finding-1");
                    return Files.writeString(Files.createDirectories(ws.resolve("output")).resolve("enhanced.json"),
                            "{\"schemaVersion\":\"2.0\",\"findings\":[{\"id\":\"finding-1\",\"extensions\":{\"org.rvport.kb-scanner.enhance-review\":{\"verdict\":\"uncertain\",\"note\":\"not enough evidence\"}}}]}");
                });
        var reviewed = runtime.run(mixed, selection(actor, projectId), context);
        assertThat(reviewed.results()).hasSize(3).allSatisfy(result ->
                assertThat(result.verdict()).isEqualTo(AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE));
        assertThat(reviewed.enhancements()).singleElement().satisfies(s -> assertThat(s.verdict()).isEqualTo(EnhancementVerdict.KEEP));
        verify(artifacts, only()).openReportSource(artifact);
        verify(dsl, only()).fetchOne(contains("kb_scan_artifacts"), eq(kb.sourceRunId()));
        assertThat(temp).isEmptyDirectory();
    }

    private ReportReviewManifest manifest(ReportMode mode) {
        var item = scannerItem("f-1");
        var revision=UUID.randomUUID();
        return new ReportReviewManifest(projectId, revision, "ctx", mode, null,
                new ReportSourceSnapshotService.Manifest(revision, "digest", List.of(), null),
                List.of(item), null, null);
    }

    @Test
    void loadBaseScanResultUsesSourceRunArtifactAndSurvivesFailures(@TempDir Path temp) throws Exception {
        // loadBaseScanResult 分支：DSL 装配时从条目 sourceRunId 解析 KB 原产骨架；
        // 查询无行→跳过；下载 IO 失败→告警继续；全空→null 合成骨架。
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        var artifacts = mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        var context = mock(cn.rvport.backend.worker.TaskExecutionContext.class);
        var executorRuntime = mock(AiEnhancementScanRuntime.class);
        var dsl = mock(org.jooq.DSLContext.class);
        var properties = new AiMigrationExecutorProperties("container", "img", "vol",
                java.time.Duration.ofMinutes(10), 1, "url", "master", temp.toString(), null,
                temp.toString(), temp.toString());
        when(context.attemptId()).thenReturn(attemptId);
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(UUID.randomUUID(), projectId,
                "REPORT_GENERATE", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 60, null, null, 0));
        when(models.resolveExecution(eq(actor), eq(projectId), any(), any())).thenReturn(resolvedConfig());
        var base = mapper().readTree("""
            {"schemaVersion":"2.0","scan":{"tool":"kb-scanner"},"project":{},"diagnostics":[],"findings":[]}
            """);
        // 条目 1：sourceRunId 有 artifact 行 → 正常下载返回骨架（ projecting 用它）
        // 条目 2：无 artifact 行 → continue
        // 条目 3：下载抛 IOException → 告警继续
        var itemWithArtifact = scannerItem("f-1");
        var itemNoArtifact = scannerItem("f-2");
        var itemBroken = scannerItem("f-3");
        var row = mock(org.jooq.Record.class);
        var artifactId = UUID.randomUUID();
        when(dsl.fetchOne(contains("kb_scan_artifacts"), any(UUID.class))).thenReturn(row, (org.jooq.Record) null);
        when(row.get("stored_artifact_id", UUID.class)).thenReturn(artifactId);
        var resource = mock(org.springframework.core.io.Resource.class);
        when(artifacts.download(artifactId)).thenReturn(
                new cn.rvport.backend.artifact.StoredArtifactResource(null, resource),
                new cn.rvport.backend.artifact.StoredArtifactResource(null, resource));
        when(resource.getInputStream()).thenReturn(
                new java.io.ByteArrayInputStream(base.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                new java.io.ByteArrayInputStream("not".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
            .thenThrow(new java.io.IOException("storage gone"));
        when(executorRuntime.execute(any(Path.class), any(AiEnhancementScanRuntime.UUIDs.class),
                any(cn.rvport.backend.worker.TaskExecutionContext.class), any(), anyMap()))
                .thenAnswer(invocation -> {
                    Path ws = invocation.getArgument(0);
                    Files.createDirectories(ws.resolve("output"));
                    Path f = ws.resolve("output/scan-result-enhanced.json");
                    Files.writeString(f, "{\"schemaVersion\":\"2.0\",\"findings\":[{\"id\":\"f-1\",\"extensions\":{\"org.rvport.kb-scanner.enhance-review\":{\"verdict\":\"uncertain\",\"note\":\"not enough evidence\"}}}],\"diagnostics\":[]}");
                    return f;
                });
        var runtime = new ReportAiReviewRuntime(models, artifacts, mapper(), dsl);
        runtime.setExecutorRuntime(executorRuntime, properties);
        var manifest = manifest(ReportMode.AI_ENHANCED);
        var reviewed = runtime.run(manifest, selection(actor, projectId), context);
        // 骨架加载不影响执行器链路结果
        assertThat(reviewed.results()).isNotEmpty();
        // fetchOne 被条目的 sourceRunId 逐个调用过
        verify(dsl, atLeastOnce()).fetchOne(contains("kb_scan_artifacts"), any(UUID.class));
    }

    private com.fasterxml.jackson.databind.ObjectMapper mapper() {
        return new com.fasterxml.jackson.databind.ObjectMapper();
    }

    private cn.rvport.backend.agentruntime.AgentModelRuntimeConfig resolvedConfig() {
        var profileRecord = new cn.rvport.backend.jooq.tables.records.ModelProfilesRecord();
        profileRecord.setId(UUID.randomUUID()); profileRecord.setOwnerUserId(actor);
        var runtimeRecord = new cn.rvport.backend.jooq.tables.records.AgentRuntimesRecord();
        runtimeRecord.setId(UUID.randomUUID()); runtimeRecord.setAgentType("OPENCODE");
        return new cn.rvport.backend.agentruntime.AgentModelRuntimeConfig(runtimeRecord, profileRecord,
                new cn.rvport.backend.codexprovider.CodexProviderResolvedConfig(true, "opencode",
                        cn.rvport.backend.codexprovider.CodexProviderType.OPENAI_COMPATIBLE,
                        "http://mock.invalid", "fixture", cn.rvport.backend.codexprovider.CodexProviderWireApi.CHAT,
                        "fake-key", 10, 1800));
    }

    private cn.rvport.backend.modelprofile.ModelExecutionSelection selection(UUID actor, UUID project) {
        return new cn.rvport.backend.modelprofile.ModelExecutionSelection(actor, UUID.randomUUID(), UUID.randomUUID());
    }

    @Test
    void aiEnhancedFailsFastWhenExecutorNotAssembled(@TempDir Path temp) throws Exception {
        // 未装配 executorRuntime → 显式失败（沙箱批处理链已随执行器改道移除，无回退路径）
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        var artifacts = mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        var context = mock(cn.rvport.backend.worker.TaskExecutionContext.class);
        when(context.attemptId()).thenReturn(attemptId);
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(UUID.randomUUID(), projectId,
                "REPORT_GENERATE", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 60, null, null, 0));
        var runtime = new ReportAiReviewRuntime(models, artifacts, new ObjectMapper());
        var manifest = manifest(ReportMode.AI_ENHANCED);
        var selection = new cn.rvport.backend.modelprofile.ModelExecutionSelection(actor, UUID.randomUUID(), UUID.randomUUID());
        assertThatThrownBy(() -> runtime.run(manifest, selection, context))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("REPORT_AI_EXECUTOR_UNAVAILABLE");
    }

    @Test
    void aiEnhancedFailsFastWhenPropertiesMissing(@TempDir Path temp) throws Exception {
        // 只装配 runtime 不装配 properties → 显式失败（无回退路径）
        var models = mock(cn.rvport.backend.modelprofile.ModelProfileService.class);
        var artifacts = mock(cn.rvport.backend.artifact.StoredArtifactService.class);
        var context = mock(cn.rvport.backend.worker.TaskExecutionContext.class);
        when(context.attemptId()).thenReturn(attemptId);
        when(context.task()).thenReturn(new cn.rvport.backend.task.TaskView(UUID.randomUUID(), projectId,
                "REPORT_GENERATE", cn.rvport.backend.task.TaskStatus.RUNNING, 0, null, actor,
                null, null, null, null, 60, null, null, 0));
        var executorRuntime = mock(AiEnhancementScanRuntime.class);
        var runtime = new ReportAiReviewRuntime(models, artifacts, new ObjectMapper());
        runtime.setExecutorRuntime(executorRuntime, null); // properties 为 null
        var manifest = manifest(ReportMode.AI_ENHANCED);
        var selection = new cn.rvport.backend.modelprofile.ModelExecutionSelection(actor, UUID.randomUUID(), UUID.randomUUID());
        assertThatThrownBy(() -> runtime.run(manifest, selection, context))
                .isInstanceOf(Exception.class);
        verifyNoInteractions(executorRuntime);
    }



    @Test
    void projectsOnlyThePinnedDictionaryAndChecksScannerIdentity(@TempDir Path dir) throws Exception {
        var id=UUID.randomUUID();
        var target=java.nio.file.Files.createDirectories(dir.resolve("input")).resolve("scan-result.json");
        var mapper=mapper();
        var header=ExecutorEnhancementProjector.skeleton(new java.io.ByteArrayInputStream("""
          {"schemaVersion":"3.0","scan":{"sourceManifestSha256":"sha"},"steps":[{}],"files":[],"edges":[],
           "findings":[{"id":"unselected"}],"diagnostics":[],"extensions":{}}
          """.getBytes()),mapper);
        for(String scenario:List.of("ok","mismatch","missing","version","legacy")){
            try(var db=new cn.rvport.backend.testfixture.JooqMockDatabase()){
                var reader=new cn.rvport.backend.kb.KbEvidenceReader(db.dsl(),mapper);
                boolean legacy=scenario.equals("legacy");
                var evidence=Map.of("evidence",(Object)Map.of("storageVersion",id.toString(),
                        "schemaVersion",legacy?"2.0":"3.0","scannerFindingId","selected"));
                var item=new ReviewItemSnapshot(id,"SCANNER","KB_FINDING",id,id,
                        "key","h",evidence,"title","title","k","src/a.c",1,1,1,1,"sha",null,null,null,null,Map.of(),actor);
                var base=switch(scenario) {
                    case "missing","legacy" -> null;
                    case "version" -> mapper.createObjectNode().put("schemaVersion","2.0");
                    default -> header;
                };
                cn.rvport.backend.testfixture.KbVersionFixture.finding(db,scenario.equals("mismatch")?"other":"selected");
                if(scenario.equals("ok")||legacy){
                    if(!legacy) cn.rvport.backend.testfixture.KbVersionFixture.finding(db,"selected");
                    int count=ExecutorEnhancementProjector.write(legacy?List.of(item):List.of(item,item),mapper,base,reader,target);
                    assertThat(count).isEqualTo(legacy?1:2);
                    var result=mapper.readTree(target.toFile());
                    assertThat(result.at("/findings/0/id").asText()).isEqualTo("selected");
                    assertThat(result.get("schemaVersion").asText()).isEqualTo("2.0");
                    assertThat(result.toString()).doesNotContain("unselected","sourceManifestSha256","steps");
                } else assertThatThrownBy(()->ExecutorEnhancementProjector.write(List.of(item),mapper,base,reader,target))
                        .isInstanceOf(java.io.IOException.class).hasMessageContaining("MISMATCH");
                db.verifyComplete();
            }
        }
    }
}
