package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import cn.rvport.backend.agentruntime.AgentModelRuntimeConfig;
import cn.rvport.backend.agentruntime.AgentRuntimeAdapter;
import cn.rvport.backend.agentruntime.AgentRuntimeAdapterRegistry;
import cn.rvport.backend.agentruntime.AgentRuntimeExecutionRequest;
import cn.rvport.backend.codexprovider.CodexProcessResult;
import cn.rvport.backend.codexprovider.CodexProviderResolvedConfig;
import cn.rvport.backend.codexprovider.CodexProviderType;
import cn.rvport.backend.codexprovider.CodexProviderWireApi;
import cn.rvport.backend.jooq.tables.records.AgentRuntimesRecord;
import cn.rvport.backend.jooq.tables.records.ModelProfilesRecord;
import cn.rvport.backend.kb.FindingView;
import cn.rvport.backend.modelprofile.ModelExecutionSelection;
import cn.rvport.backend.modelprofile.ModelProfileService;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.task.TaskView;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AiMigrationAgentRuntimeTests {
    @Test void missingAndLongAgentOutputProducesBoundedDiagnostic() {
        assertThat(AiMigrationAgentRuntime.excerptOf(null)).isEqualTo("(模型无输出)");
        assertThat(AiMigrationAgentRuntime.excerptOf("  ")).isEqualTo("(模型无输出)");
        assertThat(AiMigrationAgentRuntime.excerptOf("x".repeat(2000))).hasSize(2000);
        assertThat(AiMigrationAgentRuntime.excerptOf("x".repeat(2001))).hasSize(2003).endsWith("...");
    }

    @Test
    void patchSeriesAndGitDiffPatchDefendAgainstNullRepoOrBaseline() throws Exception {
        // 测试构造器（process 模式）→ repo 字段为 null：两个补丁派生方法的防御分支半边（355/370 行）
        var repoNullField = org.springframework.test.util.ReflectionTestUtils.getField(service, "repo");
        org.assertj.core.api.Assertions.assertThat(repoNullField).isNull();
        Object series = (Object) org.springframework.test.util.ReflectionTestUtils
                .invokeMethod(service, "patchSeries", sourceRoot, (String) null);
        org.assertj.core.api.Assertions.assertThat(series).isNull();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "gitDiffPatch",
                                sourceRoot, (String) null, context))
                .isInstanceOf(java.lang.reflect.UndeclaredThrowableException.class)
                .hasCauseInstanceOf(java.io.IOException.class)
                .hasRootCauseMessage("AI_MIGRATION_DIFF_FAILED");
    }

    final UUID project = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();
    final UUID profileId = UUID.randomUUID();
    final UUID runtimeId = UUID.randomUUID();
    final ModelProfileService models = mock(ModelProfileService.class);
    final AgentRuntimeAdapterRegistry registry = mock(AgentRuntimeAdapterRegistry.class);
    final AgentRuntimeAdapter adapter = mock(AgentRuntimeAdapter.class);
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final AiMigrationAgentRuntime service = new AiMigrationAgentRuntime(models, registry, json);
    final ModelExecutionSelection selection = new ModelExecutionSelection(actor, profileId, runtimeId);
    final TaskExecutionContext context = mock(TaskExecutionContext.class);

    @TempDir
    Path sourceRoot;

    @BeforeEach
    void setup() {
        var managed = new AgentRuntimesRecord();
        managed.setId(runtimeId);
        managed.setAgentType("OPENCODE");
        var profile = new ModelProfilesRecord();
        profile.setId(profileId);
        profile.setOwnerUserId(actor);
        var config = new AgentModelRuntimeConfig(managed, profile, new CodexProviderResolvedConfig(true, "opencode",
                CodexProviderType.OPENAI_COMPATIBLE, "http://mock.invalid", "fixture", CodexProviderWireApi.CHAT,
                "fake", 10, 1800));
        when(models.resolveExecution(actor, project, profileId, runtimeId)).thenReturn(config);
        var task = new TaskView(UUID.randomUUID(), project, "AI_MIGRATION", TaskStatus.RUNNING, 0, null, actor, null,
                null, null, null, 3600, null, null, 0);
        when(context.task()).thenReturn(task);
        when(registry.get("OPENCODE")).thenReturn(adapter);
    }

    private AiMigrationProjector.Projection projection() {
        FindingView first = finding("finding:a", "src/a.c", "intrinsic_call");
        FindingView second = finding("finding:b", "src/b.h", "macro_invocation");
        return AiMigrationProjector.project(UUID.randomUUID(), List.of(first, second));
    }

    private FindingView finding(String scannerId, String file, String factKind) {
        return new FindingView(UUID.randomUUID(), project, UUID.randomUUID(), UUID.randomUUID(), "rule", "category",
                "high", "标题", "原因", file, 1, 1, "sym", Map.of(
                        "scannerFindingId", scannerId,
                        "factKind", factKind,
                        "actionable", true),
                "建议", "fp", "DETECTED", null);
    }

    @Test
    void materializesIdempotentlyForMultipleEntriesInSameFile() throws Exception {
        Files.createDirectories(sourceRoot.resolve("src"));
        Files.writeString(sourceRoot.resolve("src/shared.h"), "#define A 1\n");
        FindingView first = finding("finding:s1", "src/shared.h", "intrinsic_call");
        FindingView second = finding("finding:s2", "src/shared.h", "macro_invocation");
        var projection = AiMigrationProjector.project(UUID.randomUUID(), List.of(first, second));
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            assertThat(Files.exists(request.workspace().resolve("baseline/src/shared.h"))).isTrue();
            Files.writeString(request.workspace().resolve("output/migration_result.json"), json.writeValueAsString(
                    Map.of("entries", List.of(
                            Map.of("id", "finding:s1", "status", "DONE"),
                            Map.of("id", "finding:s2", "status", "PENDING", "reason", "无把握")))));
            return new CodexProcessResult(0, false, "DONE", "");
        });

        var executed = service.run(projection, sourceRoot, selection, context);

        assertThat(executed.result().expectedCount()).isEqualTo(2);
    }

    @Test
    void rejectsNullProjection() {
        assertThatThrownBy(() -> service.run(null, sourceRoot, selection, context))
                .isInstanceOf(IOException.class).hasMessage("AI_MIGRATION_NO_ENTRIES");
    }

    @Test
    void skipsBlankFileEntriesWithoutInterruptingMaterialization() throws Exception {
        FindingView blankFile = new FindingView(UUID.randomUUID(), project, UUID.randomUUID(), UUID.randomUUID(),
                "rule", "category", "high", "标题", "原因", "  ", 1, 1, "sym",
                Map.of("scannerFindingId", "finding:blank", "factKind", "macros", "actionable", true),
                null, "fp", "DETECTED", null);
        FindingView nullFile = new FindingView(UUID.randomUUID(), project, UUID.randomUUID(), UUID.randomUUID(),
                "rule", "category", "high", "标题", "原因", null, null, null, "sym",
                Map.of("scannerFindingId", "finding:nofile", "factKind", "macros", "actionable", true),
                null, "fp", "DETECTED", null);
        var projection = AiMigrationProjector.project(UUID.randomUUID(), List.of(blankFile, nullFile));
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            var manifest = json.readTree(Files.readString(request.workspace().resolve("input/manifest.json")));
            org.assertj.core.api.Assertions.assertThat(manifest.path("missingFiles")).asString().doesNotContain("finding");
            Files.writeString(request.workspace().resolve("output/migration_result.json"), json.writeValueAsString(
                    Map.of("entries", List.of(
                            Map.of("id", "finding:blank", "status", "PENDING", "reason", "无文件"),
                            Map.of("id", "finding:nofile", "status", "PENDING", "reason", "无文件")))));
            return new CodexProcessResult(0, false, "DONE", "");
        });

        var executed = service.run(projection, sourceRoot, selection, context);

        assertThat(executed.result().pendingCount()).isEqualTo(2);
    }

    @Test
    void rejectsEmptyEntriesSetWithoutTouchingModel() {
        assertThatThrownBy(() -> service.run(
                new AiMigrationProjector.Projection("/app/source", 0, 0, List.of(), List.of(),
                        AiMigrationProjector.SCHEMA_VERSION, UUID.randomUUID()),
                sourceRoot, selection, context))
                .isInstanceOf(IOException.class).hasMessage("AI_MIGRATION_NO_ENTRIES");
        verifyNoInteractions(models, registry);
    }

    @Test
    void assemblesWorkspaceValidatesResultsAndProducesDiffThroughFullChain() throws Exception {
        Files.createDirectories(sourceRoot.resolve("src"));
        Files.writeString(sourceRoot.resolve("src/a.c"), "#include <immintrin.h>\n_mm256_add_epi32(a, b);\n");
        Files.writeString(sourceRoot.resolve("src/b.h"), "#ifdef HAVE_SSE2\nint pad;\n#endif\n");
        AtomicReference<Path> captured = new AtomicReference<>();
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            captured.set(request.workspace());
            assertThat(request.readOnlyInputs()).isFalse();
            assertThat(Files.exists(request.workspace().resolve(".opencode/agent/migrator.md"))).isTrue();
            assertThat(Files.exists(request.workspace().resolve(".opencode/agent/reviewer.md"))).isTrue();
            assertThat(Files.exists(request.workspace().resolve("baseline/src/a.c"))).isTrue();
            String entries = Files.readString(request.workspace().resolve("input/scan_result.json"));
            assertThat(entries).contains("finding:a").contains("suggestion_class");
            // 子进程模式的工作目录不是 /app，file_path 必须指向工作区里实际存在的源码副本
            assertThat(entries).contains(request.workspace().resolve("source").toString() + "/src/a.c");
            Files.writeString(request.workspace().resolve("source/src/a.c"),
                    "__riscv_vadd_vv_i32m1(a, b);\n");
            Files.writeString(request.workspace().resolve("output/migration_result.json"), json.writeValueAsString(
                    Map.of("entries", List.of(
                            Map.of("id", "finding:a", "status", "DONE", "changeSummary", "替换为 vadd",
                                    "files", List.of("src/a.c")),
                            Map.of("id", "finding:b", "status", "NO_WORK_NEEDED", "reason", "已有 __riscv 分支")))));
            return new CodexProcessResult(0, false, "DONE", "");
        });

        var executed = service.run(projection(), sourceRoot, selection, context);

        assertThat(executed.result().doneCount()).isEqualTo(1);
        assertThat(executed.result().noWorkNeededCount()).isEqualTo(1);
        assertThat(executed.result().missingCount()).isZero();
        assertThat(new String(executed.diffPatch(), StandardCharsets.UTF_8))
                .contains("src/a.c").contains("__riscv_vadd_vv_i32m1");
        assertThat(captured.get()).doesNotExist();
    }

    @Test
    void keepsLargePatchContentIntactAcrossRepeatedGenerations() throws Exception {
        // 回归：diff 退出后若仍 destroyForcibly，会以小概率扰动仍在读取 stdout 的线程
        // （JDK 25 实测约 3%），读取线程拿到残缺内容；若再把 IO 异常吞掉，就会返回残缺/空的补丁
        // 而运行记为成功。让每一行都发生变化以保证补丁本身很大，并重复多次覆盖该竞态。
        for (int round = 0; round < 12; round++) {
            Path root = Files.createTempDirectory("rvport-large-patch-");
            Files.createDirectories(root.resolve("src"));
            StringBuilder before = new StringBuilder("#include <immintrin.h>\n");
            StringBuilder after = new StringBuilder("// migrated\n");
            for (int i = 0; i < 6000; i++) {
                before.append("_mm256_add_epi32(a").append(i).append(", b);\n");
                after.append("__riscv_vadd_vv_i32m1(a").append(i).append(", b);\n");
            }
            Files.writeString(root.resolve("src/a.c"), before);
            // 循环内重复打桩必须用 doAnswer：when(adapter.run(any())) 会先触发上一轮的 stub，其 answer 在
            // 打桩调用里取不到参数而抛 NullPointerException。
            org.mockito.Mockito.doAnswer(invocation -> {
                AgentRuntimeExecutionRequest request = invocation.getArgument(0);
                Files.writeString(request.workspace().resolve("source/src/a.c"), after);
                Files.writeString(request.workspace().resolve("output/migration_result.json"), json.writeValueAsString(
                        Map.of("entries", List.of(
                                Map.of("id", "finding:a", "status", "DONE"),
                                Map.of("id", "finding:b", "status", "NO_WORK_NEEDED", "reason", "无需处理")))));
                return new CodexProcessResult(0, false, "DONE", "");
            }).when(adapter).run(any());

            var executed = service.run(projection(), root, selection, context);

            String patch = new String(executed.diffPatch(), StandardCharsets.UTF_8);
            assertThat(patch).as("round %d 的补丁首行", round).startsWith("diff -ruN");
            // 6000 行全部改写：补丁必须同时含首尾两处的删除行与新增行，残缺读取必失其一。
            assertThat(patch).as("round %d 必须包含首行改动", round)
                    .contains("-_mm256_add_epi32(a0, b);").contains("+__riscv_vadd_vv_i32m1(a0, b);");
            assertThat(patch).as("round %d 必须包含末行改动", round)
                    .contains("-_mm256_add_epi32(a5999, b);").contains("+__riscv_vadd_vv_i32m1(a5999, b);");
            // 补丁应与改动规模同量级（每行一删一增）；残缺读取会明显小于该值。
            assertThat(patch.length()).as("round %d 的补丁长度", round).isGreaterThan(after.length());
        }
    }

    /** 让假代理正常完成：改 a.c 并写出合法结果。入参为任务工作区。 */
    private void runSuccessfulAgent(Path workspace) throws Exception {
        Files.writeString(workspace.resolve("source/src/a.c"), "__riscv_vadd_vv_i32m1(a, b);\n");
        Files.writeString(workspace.resolve("output/migration_result.json"), json.writeValueAsString(
                Map.of("entries", List.of(
                        Map.of("id", "finding:a", "status", "DONE", "changeSummary", "替换为 vadd",
                                "files", List.of("src/a.c")),
                        Map.of("id", "finding:b", "status", "NO_WORK_NEEDED", "reason", "已有 __riscv 分支")))));
    }

    private void prepareSource() throws Exception {
        Files.createDirectories(sourceRoot.resolve("src"));
        Files.writeString(sourceRoot.resolve("src/a.c"), "#include <immintrin.h>\n_mm256_add_epi32(a, b);\n");
        Files.writeString(sourceRoot.resolve("src/b.h"), "#ifdef HAVE_SSE2\nint pad;\n#endif\n");
    }

    @Test
    void rejectsInsteadOfProducingEmptyPatchWhenAgentOverwritesBaseline() throws Exception {
        // 回归：baseline/ 是补丁的比对基准。agent 把它覆盖成与 source 相同，
        // 真实改动会从补丁里消失而运行仍记为成功。
        prepareSource();
        AtomicReference<Path> captured = new AtomicReference<>();
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            captured.set(request.workspace());
            runSuccessfulAgent(request.workspace());
            // 把 baseline 覆盖成已修改的 source
            Files.copy(request.workspace().resolve("source/src/a.c"),
                    request.workspace().resolve("baseline/src/a.c"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return new CodexProcessResult(0, false, "DONE", "");
        });

        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .isInstanceOf(IOException.class).hasMessage("AI_MIGRATION_BASELINE_MODIFIED");
        assertThat(captured.get()).doesNotExist();
    }

    @Test
    void detectsBaselineAddedOrDeletedFilesAsWell() throws Exception {
        prepareSource();
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            runSuccessfulAgent(request.workspace());
            Files.writeString(request.workspace().resolve("baseline/src/injected.c"), "int x;\n");
            return new CodexProcessResult(0, false, "DONE", "");
        });
        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .isInstanceOf(IOException.class).hasMessage("AI_MIGRATION_BASELINE_MODIFIED");
    }

    @Test
    void keepsSafeLinkTopologyInWorkspacePatchAndSourceArchive() throws Exception {
        prepareSource();
        Files.createSymbolicLink(sourceRoot.resolve("alias"),Path.of("src"));
        Files.createSymbolicLink(sourceRoot.resolve("src/back"),Path.of(".."));
        Files.createSymbolicLink(sourceRoot.resolve("x"),Path.of("y"));
        Files.createSymbolicLink(sourceRoot.resolve("y"),Path.of("x"));
        Files.createSymbolicLink(sourceRoot.resolve("dangle"),Path.of("missing"));
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            Path work=request.workspace();
            assertThat(Files.readSymbolicLink(work.resolve("source/alias"))).isEqualTo(Path.of("src"));
            assertThat(Files.readSymbolicLink(work.resolve("baseline/x"))).isEqualTo(Path.of("y"));
            runSuccessfulAgent(work);
            Files.createSymbolicLink(work.resolve("source/post"),Path.of("src/a.c"));
            byte[] data=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"sourceSnapshot",work);
            var found=new java.util.HashMap<String,String>();
            try(var tar=new org.apache.commons.compress.archivers.tar.TarArchiveInputStream(
                    new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(data)))) {
                org.apache.commons.compress.archivers.tar.TarArchiveEntry e;
                while((e=tar.getNextEntry())!=null) if(e.isSymbolicLink()) found.put(e.getName(),e.getLinkName());
            }
            assertThat(found).containsEntry("alias","src").containsEntry("post","src/a.c")
                    .containsEntry("src/back","..").containsEntry("dangle","missing");
            Files.delete(work.resolve("source/post"));
            return new CodexProcessResult(0,false,"DONE","");
        });
        assertThat(new String(service.run(projection(),sourceRoot,selection,context).diffPatch(),StandardCharsets.UTF_8))
                .contains("__riscv_vadd_vv_i32m1").doesNotContain("source/alias");
    }

    @Test
    void controlPathsCannotAliasSourceOnRetry() throws Exception {
        prepareSource();
        Files.createSymbolicLink(sourceRoot.resolve(".opencode"),Path.of("src"));
        assertThatThrownBy(()->AiMigrationAgentRuntime.checkControlPaths(sourceRoot)).hasMessage("AI_MIGRATION_CONTROL_PATH_UNSAFE");
        Files.delete(sourceRoot.resolve(".opencode"));
        Path skills=Files.createDirectories(sourceRoot.resolve(".opencode/agent"));
        Files.createSymbolicLink(skills.resolve("migrator.md"),Path.of("../../src/a.c"));
        assertThatThrownBy(()->AiMigrationAgentRuntime.checkControlPaths(sourceRoot)).hasMessage("AI_MIGRATION_CONTROL_PATH_UNSAFE");
    }

    @Test
    void detectsRetargetedLinkWithoutIncludingTargetContent() throws Exception {
        prepareSource();
        Files.createSymbolicLink(sourceRoot.resolve("alias"),Path.of("src/a.c"));
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            runSuccessfulAgent(request.workspace());
            Path alias=request.workspace().resolve("source/alias");
            Files.delete(alias);
            Files.createSymbolicLink(alias,Path.of("src/b.h"));
            return new CodexProcessResult(0,false,"DONE","");
        });
        var patch=service.run(projection(),sourceRoot,selection,context).diffPatch();
        assertThat(new String(patch,StandardCharsets.UTF_8)).contains("source/alias");
    }

    @Test
    void rejectsResultThroughAliasedOutputDirectory() throws Exception {
        prepareSource();
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            Path work=request.workspace();
            runSuccessfulAgent(work);
            Files.move(work.resolve("output"),work.resolve("other"));
            Files.createSymbolicLink(work.resolve("output"),Path.of("other"));
            return new CodexProcessResult(0,false,"DONE","");
        });
        assertThatThrownBy(()->service.run(projection(),sourceRoot,selection,context)).isInstanceOf(IOException.class).hasMessage("AI_MIGRATION_CONTROL_PATH_UNSAFE");
    }

    @Test
    void rejectsSymlinksInMigrationResultAndKeepsThemOutOfPatch() throws Exception {
        // 回归：diff 运行在 worker 容器内，跟随 source/ 里的符号链接会把 worker 可读的
        // 任意文件内容写进补丁。越界链接必须在差异生成前拒绝。
        prepareSource();
        Path outside = Files.createTempFile("rvport-outside-", ".c");
        Files.writeString(outside, "OUTSIDE-SECRET-CONTENT\nint stolen(){return 1;}\n");
        try {
            when(adapter.run(any())).thenAnswer(invocation -> {
                AgentRuntimeExecutionRequest request = invocation.getArgument(0);
                runSuccessfulAgent(request.workspace());
                Files.createSymbolicLink(request.workspace().resolve("source/leak.c"), outside);
                return new CodexProcessResult(0, false, "DONE", "");
            });

            assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                    .isInstanceOf(IOException.class).hasMessage("AI_MIGRATION_SOURCE_SYMLINK");
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void rejectsSymlinksInsideSubdirectoriesAsWell() throws Exception {
        prepareSource();
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            runSuccessfulAgent(request.workspace());
            Path sub = Files.createDirectories(request.workspace().resolve("source/src/sub"));
            Files.createSymbolicLink(sub.resolve("l.c"), request.workspace().resolve("source/src/a.c"));
            return new CodexProcessResult(0, false, "DONE", "");
        });

        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .isInstanceOf(IOException.class).hasMessage("AI_MIGRATION_SOURCE_SYMLINK");
    }

    @Test
    void generatesPatchNormallyWhenChangesProduceNoSymlinks() throws Exception {
        // 对照：拒绝符号链接不得误伤普通迁移结果。
        prepareSource();
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            runSuccessfulAgent(request.workspace());
            return new CodexProcessResult(0, false, "DONE", "");
        });

        var executed = service.run(projection(), sourceRoot, selection, context);

        assertThat(new String(executed.diffPatch(), StandardCharsets.UTF_8))
                .contains("__riscv_vadd_vv_i32m1");
    }

    @Test
    void truncatesSymlinkDiagnosticsInLogButStillRejectsWhenTooMany() throws Exception {
        prepareSource();
        Path target = Files.writeString(sourceRoot.resolve("target.c"), "int x;\n");
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            runSuccessfulAgent(request.workspace());
            // 超过日志上限（20）数量的符号链接：诊断日志只列前若干条，拒绝行为不变
            for (int i = 0; i < 25; i++) {
                Files.createSymbolicLink(request.workspace().resolve("source/link" + i), target);
            }
            return new CodexProcessResult(0, false, "DONE", "");
        });

        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .isInstanceOf(IOException.class).hasMessage("AI_MIGRATION_SOURCE_SYMLINK");
    }

    @Test
    void treeDigestSensesAddDeleteModifyAndTypeSwapRegardlessOfTraversalOrder() throws Exception {
        Path root = Files.createDirectories(sourceRoot.resolve("tree"));
        Files.createDirectories(root.resolve("d"));
        Files.writeString(root.resolve("d/a.c"), "one\n");
        Files.writeString(root.resolve("b.h"), "two\n");
        String original = AiMigrationAgentRuntime.treeDigest(root);

        // 未改动 → 指纹稳定
        assertThat(AiMigrationAgentRuntime.treeDigest(root)).isEqualTo(original);

        // 改内容
        Files.writeString(root.resolve("d/a.c"), "changed\n");
        assertThat(AiMigrationAgentRuntime.treeDigest(root)).isNotEqualTo(original);
        Files.writeString(root.resolve("d/a.c"), "one\n");
        assertThat(AiMigrationAgentRuntime.treeDigest(root)).isEqualTo(original);

        // 新增文件
        Files.writeString(root.resolve("c.c"), "three\n");
        assertThat(AiMigrationAgentRuntime.treeDigest(root)).isNotEqualTo(original);
        Files.delete(root.resolve("c.c"));

        // 文件替换为指向同内容文件的符号链接：内容相同但类型变了
        Path target = Files.writeString(root.resolve("target.h"), "two\n");
        Files.delete(root.resolve("b.h"));
        Files.createSymbolicLink(root.resolve("b.h"), target);
        assertThat(AiMigrationAgentRuntime.treeDigest(root)).isNotEqualTo(original);
    }

    @Test
    void countsAbsentSourceFilesIntoMissingFilesWithoutInterruptingRun() throws Exception {
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            var manifest = json.readTree(Files.readString(request.workspace().resolve("input/manifest.json")));
            org.assertj.core.api.Assertions.assertThat(manifest.path("missingFiles"))
                    .asString().contains("src/absent.c");
            Files.writeString(request.workspace().resolve("output/migration_result.json"), json.writeValueAsString(
                    Map.of("entries", List.of(
                            Map.of("id", "finding:a", "status", "PENDING", "reason", "源文件缺失"),
                            Map.of("id", "finding:b", "status", "PENDING", "reason", "源文件缺失")))));
            return new CodexProcessResult(0, false, "DONE", "");
        });
        FindingView absent = finding("finding:a", "src/absent.c", "intrinsic_call");
        FindingView second = finding("finding:b", "src/gone.h", "macro_invocation");
        var projection = AiMigrationProjector.project(UUID.randomUUID(), List.of(absent, second));

        var executed = service.run(projection, sourceRoot, selection, context);

        assertThat(executed.result().pendingCount()).isEqualTo(2);
        assertThat(executed.diffPatch()).isEmpty();
    }

    @Test
    void rejectsPathEscape() throws Exception {
        FindingView dotFile = finding("finding:a", ".", "intrinsic_call");
        var dotProjection = AiMigrationProjector.project(UUID.randomUUID(), List.of(dotFile));
        assertThatThrownBy(() -> service.run(dotProjection, sourceRoot, selection, context))
                .hasMessage("AI_MIGRATION_SOURCE_PATH_UNSAFE");

        FindingView escape = finding("finding:a", "../outside.c", "intrinsic_call");
        var projection = AiMigrationProjector.project(UUID.randomUUID(), List.of(escape));
        Files.createDirectories(sourceRoot.resolve("src"));

        assertThatThrownBy(() -> service.run(projection, sourceRoot, selection, context))
                .isInstanceOf(IOException.class).hasMessage("AI_MIGRATION_SOURCE_PATH_UNSAFE");
    }

    @Test
    void rejectsAgentTimeout() throws Exception {
        Files.createDirectories(sourceRoot.resolve("src"));
        Files.writeString(sourceRoot.resolve("src/a.c"), "x");
        Files.writeString(sourceRoot.resolve("src/b.h"), "y");
        when(adapter.run(any())).thenReturn(new CodexProcessResult(0, true, "", ""));
        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .hasMessage("AI_MIGRATION_AGENT_TIMEOUT");
    }

    @Test
    void rejectsNonZeroExitCode() throws Exception {
        Files.createDirectories(sourceRoot.resolve("src"));
        Files.writeString(sourceRoot.resolve("src/a.c"), "x");
        Files.writeString(sourceRoot.resolve("src/b.h"), "y");
        when(adapter.run(any())).thenReturn(new CodexProcessResult(1, false, "FAIL: x", ""));
        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .hasMessage("AI_MIGRATION_AGENT_FAILED");
    }

    @Test
    void rejectsTamperedInput() throws Exception {
        Files.createDirectories(sourceRoot.resolve("src"));
        Files.writeString(sourceRoot.resolve("src/a.c"), "x");
        Files.writeString(sourceRoot.resolve("src/b.h"), "y");
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            Files.writeString(request.workspace().resolve("input/scan_result.json"), "\n# tampered",
                    StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
            return new CodexProcessResult(0, false, "DONE", "");
        });
        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .hasMessage("AI_MIGRATION_INPUT_MODIFIED");
    }

    @Test
    void rejectsOutputWithAllUnknownEntries() throws Exception {
        Files.createDirectories(sourceRoot.resolve("src"));
        Files.writeString(sourceRoot.resolve("src/a.c"), "x");
        Files.writeString(sourceRoot.resolve("src/b.h"), "y");
        when(adapter.run(any())).thenAnswer(invocation -> {
            AgentRuntimeExecutionRequest request = invocation.getArgument(0);
            Files.writeString(request.workspace().resolve("output/migration_result.json"),
                    "{\"entries\":[{\"id\":\"finding:zz\",\"status\":\"DONE\"}]}");
            return new CodexProcessResult(0, false, "DONE", "");
        });
        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .hasMessage("AGENT_OUTPUT_INVALID");
    }

    @Test
    void rejectsMissingOutputFile() throws Exception {
        Files.createDirectories(sourceRoot.resolve("src"));
        when(adapter.run(any())).thenAnswer(invocation -> new CodexProcessResult(0, false, "DONE", ""));
        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .hasMessage("AGENT_OUTPUT_INVALID");
    }

    @Test
    void rejectsMissingModelSelectionAndCoversStaticUtilityBoundaries() throws Exception {
        assertThatThrownBy(() -> service.resolveExecution(null, actor, project))
                .isInstanceOf(Exception.class);
        var tmp = java.nio.file.Files.createTempDirectory("agent-runtime-statics");
        var shortFile = tmp.resolve("short.txt");
        java.nio.file.Files.writeString(shortFile, "abc");
        assertThat(AiMigrationAgentRuntime.excerpt(shortFile)).isEqualTo("abc");
        var longFile = tmp.resolve("long.txt");
        java.nio.file.Files.writeString(longFile, "x".repeat(5000));
        assertThat(AiMigrationAgentRuntime.excerpt(longFile)).hasSize(4099).endsWith("...");
        // 目录树指纹：目录、普通文件、断裂符号链接（O 类）都参与且内容稳定
        var root = tmp.resolve("tree");
        java.nio.file.Files.createDirectories(root.resolve("sub"));
        java.nio.file.Files.writeString(root.resolve("sub/f.c"), "int f;\n");
        var digestPlain = AiMigrationAgentRuntime.treeDigest(root);
        Files.createSymbolicLink(root.resolve("broken"), java.nio.file.Path.of("no-such-target"));
        var digestBroken = AiMigrationAgentRuntime.treeDigest(root);
        assertThat(digestPlain).isNotEqualTo(digestBroken);
        assertThat(AiMigrationAgentRuntime.treeDigest(root)).isEqualTo(digestBroken);
    }

    @Test
    void materializesAllNonEntryFilesIntoWorkspace() throws Exception {
        prepareSource();
        Files.writeString(sourceRoot.resolve("Makefile"), "all:\n\ttrue\n");
        AtomicReference<Path> captured = new AtomicReference<>();
        when(adapter.run(any())).thenAnswer(invocation -> {
            var request = invocation.getArgument(0, AgentRuntimeExecutionRequest.class);
            captured.set(request.workspace());
            runSuccessfulAgent(request.workspace());
            // 非 git 模式运行结束后工作区即被清理，断言在 agent 桩内完成
            var ws = request.workspace();
            // 非条目文件（构建配置等）进入 source/ 与 baseline/：agent 可读构建配置做必要性分析
            assertThat(Files.exists(ws.resolve("source/Makefile"))).isTrue();
            assertThat(Files.exists(ws.resolve("baseline/Makefile"))).isTrue();
            assertThat(Files.exists(ws.resolve("source/src/b.h"))).isTrue();
            return new CodexProcessResult(0, false, "DONE", "");
        });
        service.run(projection(), sourceRoot, selection, context);
        assertThat(captured.get()).isNotNull();
    }

    @Test
    void warnsButDoesNotBlockOnNonEntryFileChanges() throws Exception {
        prepareSource();
        when(adapter.run(any())).thenAnswer(invocation -> {
            var request = invocation.getArgument(0, AgentRuntimeExecutionRequest.class);
            runSuccessfulAgent(request.workspace());
            // 真实迁移天然会改构建配置/新建文件：越界改动记告警但正常运行
            Files.writeString(request.workspace().resolve("source/Makefile"), "all:\n\ttrue\n");
            return new CodexProcessResult(0, false, "DONE", "");
        });
        var executed = service.run(projection(), sourceRoot, selection, context);
        assertThat(new String(executed.diffPatch(), java.nio.charset.StandardCharsets.UTF_8))
                .contains("Makefile");
        verify(context).log(org.mockito.ArgumentMatchers.eq(cn.rvport.backend.task.TaskLogType.STDOUT),
                org.mockito.ArgumentMatchers.contains("AI_MIGRATION_DIFF_SCOPE_NOTE"));
    }

    @Test
    void failsFastBeforeStartingContainerWhenModelConnectionInfoMissing() throws Exception {
        prepareSource();
        // Base URL 缺失：不触达 adapter（不起容器/子进程），以业务错误码快速失败
        var blank = new AgentModelRuntimeConfig(new AgentRuntimesRecord(), new ModelProfilesRecord(),
                new CodexProviderResolvedConfig(true, "opencode", CodexProviderType.OPENAI_COMPATIBLE,
                        "", "fixture", CodexProviderWireApi.CHAT, "", 10, 1800));
        when(models.resolveExecution(actor, project, profileId, runtimeId)).thenReturn(blank);
        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("AI_MIGRATION_MODEL_NOT_CONFIGURED");
        verify(adapter, never()).run(any());
        // API Key 缺失：同样快速失败
        var noKey = new AgentModelRuntimeConfig(new AgentRuntimesRecord(), new ModelProfilesRecord(),
                new CodexProviderResolvedConfig(true, "opencode", CodexProviderType.OPENAI_COMPATIBLE,
                        "http://mock.invalid", "fixture", CodexProviderWireApi.CHAT, " ", 10, 1800));
        when(models.resolveExecution(actor, project, profileId, runtimeId)).thenReturn(noKey);
        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("AI_MIGRATION_MODEL_NOT_CONFIGURED");
        verify(adapter, never()).run(any());
        // 模型名缺失：同样快速失败
        var noModel = new AgentModelRuntimeConfig(new AgentRuntimesRecord(), new ModelProfilesRecord(),
                new CodexProviderResolvedConfig(true, "opencode", CodexProviderType.OPENAI_COMPATIBLE,
                        "http://mock.invalid", " ", CodexProviderWireApi.CHAT, "k", 10, 1800));
        when(models.resolveExecution(actor, project, profileId, runtimeId)).thenReturn(noModel);
        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("AI_MIGRATION_MODEL_NOT_CONFIGURED");
        verify(adapter, never()).run(any());
        // 字段为 null（而非空白）：isBlank 的 null 分支同样快速失败
        var nullFields = new AgentModelRuntimeConfig(new AgentRuntimesRecord(), new ModelProfilesRecord(),
                new CodexProviderResolvedConfig(true, "opencode", CodexProviderType.OPENAI_COMPATIBLE,
                        null, "fixture", CodexProviderWireApi.CHAT, null, 10, 1800));
        when(models.resolveExecution(actor, project, profileId, runtimeId)).thenReturn(nullFields);
        assertThatThrownBy(() -> service.run(projection(), sourceRoot, selection, context))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("AI_MIGRATION_MODEL_NOT_CONFIGURED");
        verify(adapter, never()).run(any());
    }
}
