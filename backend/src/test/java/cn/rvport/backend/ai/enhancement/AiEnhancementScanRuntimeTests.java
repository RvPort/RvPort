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

    private void stubContainerWritesResult(Path workspace, String schemaVersion) throws IOException, InterruptedException {
        when(containers.executeAttempt(eq(taskId), any(Path.class), any(Path.class), anyMap(), any(), any(),
                eq(attemptId), any(Path.class), any(), any(Path.class), any())).thenAnswer(invocation -> {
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
        // 重载解析陷阱：6 参重载对前 6 参数类型兼容——verify 用全 any() 的 11 参形式强制选择，env 从 stub 的 invocation 捕获。
        assertThat(capturedEnvironment)
                .containsEntry("AI_MIGRATION_SKILL_PATH", AiEnhancementScanRuntime.ENHANCE_SKILL_PATH)
                .doesNotContainKey("API_KEY"); // 模型凭据由 handler 注入，runtime 不感知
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
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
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
                eq(attemptId), any(Path.class), any(), any(Path.class), any()))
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
                eq(attemptId), any(Path.class), any(), any(Path.class), any())).thenAnswer(invocation -> {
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
    }
}
