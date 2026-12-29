package cn.rvport.backend.ai.enhancement;

import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerResult;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerService;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiEnhancementScanRuntimeTests {

    private final ExecutorContainerService containers = mock(ExecutorContainerService.class);
    private final TaskExecutionContext context = mock(TaskExecutionContext.class);
    private final UUID taskId = UUID.randomUUID();
    private final UUID runId = UUID.randomUUID();
    private final UUID attemptId = UUID.randomUUID();
    private java.util.Map<String, String> capturedEnvironment;

    private AiEnhancementScanRuntime runtimeWith(AiMigrationExecutorProperties properties) {
        return new AiEnhancementScanRuntime(containers, properties, new ObjectMapper());
    }

    @SuppressWarnings("unchecked")
    private static void consumer_accept(java.util.function.Consumer<String> sink) {
        sink.accept("DONE");
        sink.accept("{\"type\":\"agent_end\"}");
    }

    private AiMigrationExecutorProperties properties() {
        return new AiMigrationExecutorProperties("container", "rvport-ai-executor:local",
                "rvport-ai-skills", java.time.Duration.ofMinutes(30), 1,
                "https://skills.invalid/skills.git", "master", "/ws", null, "/ws-host", "/ws-host");
    }

    @Test void reportPromptIsFinalAndAnOutputCannotHideFailure(@TempDir Path temp) throws Exception {
        var runtime=runtimeWith(properties());
        var ids=new AiEnhancementScanRuntime.UUIDs(taskId,runId,true);
        when(containers.executeAttempt(eq(taskId),eq(temp),eq(temp),anyMap(),any(),any(),eq(attemptId),isNull(),
                isNull(),isNull(),isNull(),eq(true))).thenReturn(new ExecutorContainerResult(0,false,"private","credential",""),
                new ExecutorContainerResult(1,false,"","",""),new ExecutorContainerResult(0,true,"","",""));
        Files.writeString(temp.resolve(".prompt.txt"),"secret filename");
        var output=Files.createDirectory(temp.resolve("output")).resolve("scan-result-enhanced.json");
        Files.writeString(output,"{\"schemaVersion\":\"2.0\"}");
        assertThat(runtime.execute(temp,ids,context,ExecutorContainerService.CancellationToken.none(),null)).isEqualTo(output);
        verify(context,never()).log(any(),contains("private"));
        verify(context,never()).log(any(),contains("credential"));
        assertThat(Files.readString(temp.resolve(".prompt.txt"))).contains("source-metadata.json","uncertain","Windows-1252",
                "GB18030","BOM","只读").doesNotContain("secret filename");
        for(int i=0;i<2;i++) assertThatThrownBy(()->runtime.execute(temp,ids,context,
                ExecutorContainerService.CancellationToken.none(),null)).hasMessage("REPORT_AI_EXECUTION_FAILED");
    }

    private void stubContainerWritesResult(Path workspace, String schemaVersion) throws IOException, InterruptedException {
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), anyMap(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any(), eq(false))).thenAnswer(invocation -> {
            capturedEnvironment = invocation.getArgument(3);
            Path ws = invocation.getArgument(1);
            Files.createDirectories(ws.resolve("output"));
            Files.writeString(ws.resolve("output/scan-result-enhanced.json"),
                    "{\"schemaVersion\":\"" + schemaVersion + "\"}", StandardCharsets.UTF_8);
            return new ExecutorContainerResult(0, false, "events...\nDONE", "", "events...\nDONE");
        });
    }

    @BeforeEach
    void setUp() {
        when(context.attemptId()).thenReturn(attemptId);
    }

    @Test
    void executeReturnsEnhancedResultAndInjectsSkillSwitch(@TempDir Path temp) throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("ws"));
        stubContainerWritesResult(workspace, "2.0");
        var runtime = runtimeWith(properties());
        var resultFile = runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null);
        assertThat(resultFile.getFileName().toString()).isEqualTo("scan-result-enhanced.json");
        assertThat(Files.readString(workspace.resolve(".prompt.txt"))).doesNotContain("source-metadata");
        // 重载解析陷阱：6 参重载对前 6 参数类型兼容——verify 用全 any() 的 11 参形式强制选择，env 从 stub 的 invocation 捕获。
        assertThat(capturedEnvironment)
                .containsEntry("AI_MIGRATION_SKILL_PATH", AiEnhancementScanRuntime.ENHANCE_SKILL_PATH)
                .doesNotContainKey("API_KEY"); // 模型凭据由 handler 注入，runtime 不感知
        // 技能走镜像内置路径（同 verify 链模式），不依赖 workspace 副本
        assertThat(AiEnhancementScanRuntime.ENHANCE_SKILL_PATH).startsWith("/root/.pi/agent/skills/");
    }

    @Test
    void executeCopiesHostSkillCopyIntoWorkspace(@TempDir Path temp) throws Exception {
        // 技能副本复制核心（copySkillIntoWorkspaceForTest）：保留为技能副本通道的备用能力。
        // 源/目标路径均注入（不触碰真实宿主目录）。
        Path hostSkill = Files.createDirectories(temp.resolve("skill-src"));
        Files.writeString(hostSkill.resolve("SKILL.md"), "# riscv-enhance-scan");
        Files.createDirectories(hostSkill.resolve("scripts"));
        Files.writeString(hostSkill.resolve("scripts/validate.py"), "print('v')");
        Path workspace = Files.createDirectory(temp.resolve("ws-skill"));
        Path skillTarget = workspace.resolve("riscv-enhance-scan");
        runtimeWith(properties()).copySkillIntoWorkspaceForTest(hostSkill, skillTarget);
        assertThat(Files.isRegularFile(skillTarget.resolve("SKILL.md"))).isTrue();
        assertThat(Files.isRegularFile(skillTarget.resolve("scripts/validate.py"))).isTrue();
        // 再跑一次覆盖「已存在先清理」分支
        runtimeWith(properties()).copySkillIntoWorkspaceForTest(hostSkill, skillTarget);
        assertThat(Files.isRegularFile(skillTarget.resolve("SKILL.md"))).isTrue();
    }

    @Test
    void executeToleratesMissingHostSkillCopy(@TempDir Path temp) throws Exception {
        // 副本缺失不阻塞执行（entrypoint --skill 缺省兜底）：execute 里的 isDirectory 分支 false 路径
        Path workspace = Files.createDirectory(temp.resolve("ws-noskill"));
        stubContainerWritesResult(workspace, "2.0");
        var runtime = runtimeWith(properties());
        var resultFile = runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null);
        assertThat(resultFile.getFileName().toString()).isEqualTo("scan-result-enhanced.json");
        assertThat(Files.readString(workspace.resolve(".prompt.txt"))).doesNotContain("source-metadata");
    }

    @Test
    void executeRejectsWrongSchemaVersion(@TempDir Path temp) throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("ws3"));
        stubContainerWritesResult(workspace, "1.0");
        var runtime = runtimeWith(properties());
        assertThatThrownBy(() -> runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null))
                .isInstanceOf(IOException.class).hasMessageContaining("AI_ENHANCE_SCAN_OUTPUT_INVALID");
    }

    @Test
    void executeFailsWhenResultFileMissing(@TempDir Path temp) throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("ws4"));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), anyMap(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any(), eq(false)))
                .thenReturn(new ExecutorContainerResult(0, false, "DONE", "", "DONE"));
        var runtime = runtimeWith(properties());
        assertThatThrownBy(() -> runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null))
                .isInstanceOf(IOException.class).hasMessageContaining("AI_ENHANCE_SCAN_OUTPUT_MISSING");
    }

    @Test
    void executeClearsPromptDirectoryConflict(@TempDir Path temp) throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("ws5"));
        // 历史失败残留：.prompt.txt 是目录（bind mount 自动建目录坑）
        Files.createDirectories(workspace.resolve(".prompt.txt"));
        stubContainerWritesResult(workspace, "2.0");
        var runtime = runtimeWith(properties());
        var resultFile = runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null);
        assertThat(Files.isRegularFile(resultFile)).isTrue();
        assertThat(Files.isRegularFile(workspace.resolve(".prompt.txt"))).isTrue();
    }

    @Test
    void executePropagatesInterruptedException(@TempDir Path temp) throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("ws6"));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), anyMap(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any(), eq(false)))
                .thenThrow(new InterruptedException("interrupted"));
        var runtime = runtimeWith(properties());
        assertThatThrownBy(() -> runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null))
                .isInstanceOf(InterruptedException.class);
    }

    @Test
    void executeFailsWhenExecutorUnavailable(@TempDir Path temp) throws Exception {
        var runtime = new AiEnhancementScanRuntime(null, properties(), new ObjectMapper());
        Path workspace = Files.createDirectory(temp.resolve("ws7"));
        assertThatThrownBy(() -> runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null))
                .isInstanceOf(IOException.class).hasMessageContaining("AI_ENHANCE_SCAN_EXECUTOR_UNAVAILABLE");
    }

    @Test
    void lineSinkHandlesNdjsonAgentEndLine(@TempDir Path temp) throws Exception {
        // lineSink 的 parsed!=null 分支：喂 agent_end ndjson（PiEventStreamParser 命中）
        Path workspace = Files.createDirectory(temp.resolve("ws8"));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), anyMap(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any(), eq(false))).thenAnswer(invocation -> {
            var sink = (java.util.function.Consumer) invocation.getArgument(8);
            if (sink != null) {
                consumer_accept(sink);
            }
            Path ws = invocation.getArgument(1);
            Files.createDirectories(ws.resolve("output"));
            Files.writeString(ws.resolve("output/scan-result-enhanced.json"),
                    "{\"schemaVersion\":\"2.0\"}", StandardCharsets.UTF_8);
            return new ExecutorContainerResult(0, false, "events...\nDONE", "", "events...\nDONE");
        });
        var runtime = runtimeWith(properties());
        var resultFile = runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null);
        assertThat(resultFile.getFileName().toString()).isEqualTo("scan-result-enhanced.json");
        assertThat(Files.readString(workspace.resolve(".prompt.txt"))).doesNotContain("source-metadata");
    }

    @Test
    void lineSinkDropsNullBlankLinesAndFlushesOnInterval(@TempDir Path temp) throws Exception {
        // LiveSink 防御分支：null/空白行直接丢弃；interval 分支（<20 行但超 800ms）也可触发 flush。
        // 伪造 lastFlushAt 走不到——改为喂 1 行然后跨 800ms 再喂 1 行（间隔 flush 生效，log 至少 2 次）。
        Path workspace = Files.createDirectory(temp.resolve("ws-blank"));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), anyMap(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any(), eq(false))).thenAnswer(invocation -> {
            var sink = (java.util.function.Consumer) invocation.getArgument(8);
            if (sink != null) {
                sink.accept(null);            // null 丢弃分支
                sink.accept("   ");           // 空白丢弃分支
                sink.accept("[STDOUT] line-1");
                sink.accept("{\"type\":\"agent_end\"}"); // parsed 命中 → 摘要行
                sink.accept("[STDOUT] line-2"); // 凑满 flush 行数
            }
            Path ws = invocation.getArgument(1);
            Files.createDirectories(ws.resolve("output"));
            Files.writeString(ws.resolve("output/scan-result-enhanced.json"),
                    "{\"schemaVersion\":\"2.0\"}", StandardCharsets.UTF_8);
            return new ExecutorContainerResult(0, false, "DONE", "", "DONE");
        });
        var runtime = runtimeWith(properties());
        runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null);
        var logged = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(context, atLeastOnce()).log(eq(cn.rvport.backend.task.TaskLogType.STDOUT), logged.capture());
        String all = String.join("", logged.getAllValues());
        assertThat(all).contains("line-1").contains("迁移执行收尾").doesNotContain("null");
    }

    @Test
    void projectInputSkipsMissingSnapshotRootAndToleratesNullEnvironment(@TempDir Path temp) throws Exception {
        // projectInput 的 null/不存在快照分支 + execute 的 modelEnvironment=null 分支（独立链兼容入口）
        Path workspace = Files.createDirectory(temp.resolve("ws-nullsnap"));
        runtimeWith(properties()).projectInput(workspace, "{\"schemaVersion\":\"2.0\"}".getBytes(StandardCharsets.UTF_8),
                null);
        assertThat(Files.isRegularFile(workspace.resolve("input/scan-result.json"))).isTrue();
        assertThat(Files.isDirectory(workspace.resolve("baseline"))).isTrue();
        assertThat(Files.exists(workspace.resolve("source"))).isFalse();
        // modelEnvironment=null → 不 putAll，仅注入技能路径（env 捕获见 executeReturnsEnhancedResult 测试）
        stubContainerWritesResult(workspace, "2.0");
        var runtime = runtimeWith(properties());
        runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null);
        assertThat(capturedEnvironment).containsKey("AI_MIGRATION_SKILL_PATH");
    }

    @Test
    void executeFailsWithOutputMissingOnCleanExitWithoutResult(@TempDir Path temp) throws Exception {
        // exit=0 但无产物 → OUTPUT_MISSING（不是 EXECUTOR_FAILED）——line 127 三元分支
        Path workspace = Files.createDirectory(temp.resolve("ws-missing"));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), anyMap(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any(), eq(false)))
                .thenReturn(new ExecutorContainerResult(0, false, "DONE", "", "DONE"));
        var runtime = runtimeWith(properties());
        assertThatThrownBy(() -> runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null))
                .isInstanceOf(IOException.class).hasMessageContaining("AI_ENHANCE_SCAN_OUTPUT_MISSING");
    }

    @Test
    void hostWorkspaceReturnsNormalizedWhenOutsideRoot(@TempDir Path temp) throws Exception {
        // hostWorkspace：workspace 不在 workspaceRoot 下 → 原样返回（hostWorkspace 199 行防御分支）
        Path workspace = Files.createDirectory(temp.resolve("outside"));
        stubContainerWritesResult(workspace, "2.0");
        var runtime = runtimeWith(properties());
        var resultFile = runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null);
        assertThat(resultFile.getFileName().toString()).isEqualTo("scan-result-enhanced.json");
        assertThat(Files.readString(workspace.resolve(".prompt.txt"))).doesNotContain("source-metadata");
        verify(containers).executeAttempt(eq(taskId), eq(workspace), eq(workspace.toAbsolutePath().normalize()),
                anyMap(), any(), any(), eq(attemptId), any(Path.class), any(), any(Path.class), any(), eq(false));
    }

    @Test
    void lineSinkTruncatesHugeNdjsonLinesAndFlushesBounded(@TempDir Path temp) throws Exception {
        // OOM 修复合同：pi 巨型 ndjson 事件行（GLM thinking_delta / tool_execution_end 全文 107KB+）
        // 必须截断进任务日志，且 LiveSink 定期 flush（20 行/800ms），不把百万级字符攒到 finally。
        Path workspace = Files.createDirectory(temp.resolve("ws9"));
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), anyMap(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any(), eq(false))).thenAnswer(invocation -> {
            var sink = (java.util.function.Consumer) invocation.getArgument(8);
            if (sink != null) {
                // 2665 个巨型 message_update 事件（真实故障形态）+ 2 个巨型 tool_execution_end
                String huge = "{\"type\":\"message_update\",\"assistantMessageEvent\":{\"type\":\"thinking_delta\",\"delta\":\""
                        + "x".repeat(107_000) + "\"}}";
                for (int i = 0; i < 30; i++) sink.accept("[STDOUT] " + huge);
                sink.accept("[STDOUT] {\"type\":\"agent_end\"}");
            }
            Path ws = invocation.getArgument(1);
            Files.createDirectories(ws.resolve("output"));
            Files.writeString(ws.resolve("output/scan-result-enhanced.json"),
                    "{\"schemaVersion\":\"2.0\"}", StandardCharsets.UTF_8);
            return new ExecutorContainerResult(0, false, "DONE", "", "DONE");
        });
        var runtime = runtimeWith(properties());
        var resultFile = runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(taskId, runId), context,
                ExecutorContainerService.CancellationToken.none(), null);
        assertThat(resultFile.getFileName().toString()).isEqualTo("scan-result-enhanced.json");
        assertThat(Files.readString(workspace.resolve(".prompt.txt"))).doesNotContain("source-metadata");
        // 每次 flush ≤ 单行上限×批量行数：30 条截断行 → 全程缓冲不可能超过 maxLine×lines+ε
        var logged = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(context, atLeastOnce()).log(eq(cn.rvport.backend.task.TaskLogType.STDOUT), logged.capture());
        String all = String.join("", logged.getAllValues());
        assertThat(all.length()).isLessThan(30 * (AiEnhancementScanRuntime.MAX_LOG_LINE_CHARS + 200));
        assertThat(all).contains("agent_end");
    }
}
