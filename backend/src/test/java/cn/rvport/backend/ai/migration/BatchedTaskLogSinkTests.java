package cn.rvport.backend.ai.migration;

import cn.rvport.backend.ai.migration.AiMigrationAgentRuntime.BatchedTaskLogSink;
import cn.rvport.backend.task.TaskLogType;
import cn.rvport.backend.worker.TaskExecutionContext;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.assertj.core.api.Assertions.assertThat;

import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class BatchedTaskLogSinkTests {

    private static int bufferedLines(BatchedTaskLogSink sink) throws Exception {
        Field f = BatchedTaskLogSink.class.getDeclaredField("bufferedLines");
        f.setAccessible(true);
        return f.getInt(sink);
    }

    @Test
    void stderrLinesRouteToStderrLog() {
        var context = mock(TaskExecutionContext.class);
        var sink = new BatchedTaskLogSink(context);
        sink.accept("[STDERR] boom");
        sink.flush();
        verify(context).log(TaskLogType.STDERR, "[STDERR] boom\n");
    }

    @Test
    void plainLinesRouteToStdoutLog() {
        var context = mock(TaskExecutionContext.class);
        var sink = new BatchedTaskLogSink(context);
        sink.accept("[STDOUT] step done");
        sink.flush();
        verify(context).log(TaskLogType.STDOUT, "[STDOUT] step done\n");
    }

    @Test
    void blankOrNullLinesAreIgnored() {
        var context = mock(TaskExecutionContext.class);
        var sink = new BatchedTaskLogSink(context);
        sink.accept("  ");
        sink.accept(null);
        sink.flush();
        verifyNoInteractions(context);
    }

    @Test
    void flushesMergedBatchAtLineThreshold() throws Exception {
        var context = mock(TaskExecutionContext.class);
        var sink = new BatchedTaskLogSink(context);
        var expected = new StringBuilder();
        for (int i = 0; i < BatchedTaskLogSink.FLUSH_LINES; i++) {
            sink.accept("[STDOUT] line-" + i);
            expected.append("[STDOUT] line-").append(i).append('\n');
        }
        verify(context, times(1)).log(TaskLogType.STDOUT, expected.toString());
        assertThat(bufferedLines(sink)).isZero();
    }

    @Test
    void hugeLinesAreTruncatedToTaskLogCap() {
        // 真机 OOM 教训：pi 巨型 ndjson 事件（GLM thinking_delta / 工具全文 107KB+）
        // 原样攒进无界行缓冲 → StringBuilder 涨破 2^31 → worker OOM → 任务卡死。
        // 合同：任务日志单行截断到 MAX_LOG_LINE_CHARS，附截断标记；全量原文仍落 executor.log。
        var context = mock(TaskExecutionContext.class);
        var sink = new BatchedTaskLogSink(context);
        String huge = "[STDOUT] {\"type\":\"message_update\",\"delta\":\"" + "x".repeat(107_000) + "\"}";
        sink.accept(huge);
        sink.flush();
        var logged = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(context).log(org.mockito.ArgumentMatchers.eq(TaskLogType.STDOUT), logged.capture());
        String line = logged.getValue();
        assertThat(line.length()).isLessThan(BatchedTaskLogSink.MAX_LOG_LINE_CHARS + 200);
        assertThat(line).contains("…[truncated " + (huge.length() - BatchedTaskLogSink.MAX_LOG_LINE_CHARS) + " chars]");
        // 正常行不受影响
        sink.accept("[STDOUT] normal line");
        sink.flush();
        var logged2 = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(context, org.mockito.Mockito.times(2)).log(org.mockito.ArgumentMatchers.eq(TaskLogType.STDOUT), logged2.capture());
        assertThat(logged2.getAllValues().get(1)).isEqualTo("[STDOUT] normal line\n");
    }

    @Test
    void executorOutcomeSkippedWhenBothStreamsBlank() {
        var context = mock(TaskExecutionContext.class);
        AiMigrationAgentRuntime.logExecutorOutcomeToTask(context,
                new cn.rvport.backend.ai.migration.executor.ExecutorContainerResult(0, false, "", "", ""));
        verifyNoInteractions(context);
    }

    @Test
    void executorOutcomeSummaryLoggedWhenOnlyStdoutPresent() {
        var context = mock(TaskExecutionContext.class);
        AiMigrationAgentRuntime.logExecutorOutcomeToTask(context,
                new cn.rvport.backend.ai.migration.executor.ExecutorContainerResult(0, false, "out text", "", "out text"));
        verify(context).log(org.mockito.ArgumentMatchers.eq(TaskLogType.STDOUT),
                contains("[执行器输出] exit=0"));
        verify(context, times(1)).log(org.mockito.Mockito.any(), org.mockito.Mockito.anyString());
    }

    @Test
    void executorOutcomeSummaryLoggedWhenStderrPresent() {
        var context = mock(TaskExecutionContext.class);
        AiMigrationAgentRuntime.logExecutorOutcomeToTask(context,
                new cn.rvport.backend.ai.migration.executor.ExecutorContainerResult(1, true, "", "boom", "boom"));
        verify(context).log(org.mockito.ArgumentMatchers.eq(TaskLogType.STDOUT),
                contains("timedOut=true"));
        verify(context, times(1)).log(org.mockito.Mockito.any(), org.mockito.Mockito.anyString());
    }

    @Test
    void executorOutcomeSummaryLoggedWhenBothStreamsPresent() {
        var context = mock(TaskExecutionContext.class);
        AiMigrationAgentRuntime.logExecutorOutcomeToTask(context,
                new cn.rvport.backend.ai.migration.executor.ExecutorContainerResult(0, false, "o", "e", "o\ne"));
        verify(context).log(org.mockito.ArgumentMatchers.eq(TaskLogType.STDOUT),
                contains("stdoutChars=1 stderrChars=1"));
        verify(context, times(1)).log(org.mockito.Mockito.any(), org.mockito.Mockito.anyString());
    }
}
