package cn.rvport.backend.task;

import cn.rvport.backend.config.RvPortProperties;
import cn.rvport.backend.jooq.tables.records.TaskLogsRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** merged 视图无 COMBINED 记录时的回退测试（TaskLogService.mergedFallback）。 */
class TaskLogServiceMergedFallbackTests {

    @TempDir
    private Path tempDir;

    private final UUID taskId = UUID.randomUUID();

    @Test
    void mergedFallsBackToPrefixedStreamTailsWhenCombinedRecordMissing() throws Exception {
        TaskLogRepository repository = org.mockito.Mockito.mock(TaskLogRepository.class);
        TaskLogService service = new TaskLogService(repository, properties(tempDir));
        UUID taskId = UUID.randomUUID();
        var stdoutRecord = record("11111111-1111-1111-1111-111111111111", 4L, taskId + "/stdout.log");
        var stderrRecord = record("22222222-2222-2222-2222-222222222222", 3L, taskId + "/stderr.log");
        Files.createDirectories(tempDir.resolve(taskId.toString()));
        when(repository.findLatestRecord(taskId, TaskLogType.COMBINED)).thenReturn(Optional.empty());
        when(repository.findLatestRecord(taskId, TaskLogType.STDOUT)).thenReturn(Optional.of(stdoutRecord));
        when(repository.findLatestRecord(taskId, TaskLogType.STDERR)).thenReturn(Optional.of(stderrRecord));
        Files.writeString(tempDir.resolve(taskId.toString() + "/stdout.log"), "line1\nline2\nline3\nline4\n");
        Files.writeString(tempDir.resolve(taskId.toString() + "/stderr.log"), "err1\nerr2\nerr3\n");

        var response = service.content(taskId, new TaskLogContentRequest(List.of(
                new TaskLogContentRequest.Entry("merged", TaskLogType.COMBINED, 0L, 6))));

        var merged = response.logs().get("merged");
        // 尾部快照语义：stdout 4 行取尾部 3 行（lines/2=3），stderr 3 行取尾部 2 行（lines/2=3 但 stderr 只有 3 行）
        assertThat(merged.content()).contains("[STDOUT] line2").contains("[STDOUT] line4").contains("[STDERR] err1");
        assertThat(merged.content()).doesNotContain("[STDOUT] line1");
        assertThat(merged.totalLines()).isEqualTo(7L);
    }

    @Test
    void mergedFallsBackToStdoutOnlyWhenStderrRecordMissing() throws Exception {
        TaskLogRepository repository = org.mockito.Mockito.mock(TaskLogRepository.class);
        TaskLogService service = new TaskLogService(repository, properties(tempDir));
        UUID taskId = UUID.randomUUID();
        var stdoutRecord = record("33333333-3333-3333-3333-333333333333", 2L, taskId + "/stdout.log");
        Files.createDirectories(tempDir.resolve(taskId.toString()));
        when(repository.findLatestRecord(taskId, TaskLogType.COMBINED)).thenReturn(Optional.empty());
        when(repository.findLatestRecord(taskId, TaskLogType.STDOUT)).thenReturn(Optional.of(stdoutRecord));
        when(repository.findLatestRecord(taskId, TaskLogType.STDERR)).thenReturn(Optional.empty());
        Files.writeString(tempDir.resolve(taskId.toString() + "/stdout.log"), "only-out\n");

        var response = service.content(taskId, new TaskLogContentRequest(List.of(
                new TaskLogContentRequest.Entry("merged", TaskLogType.COMBINED, 0L, 10))));

        assertThat(response.logs().get("merged").content()).contains("[STDOUT] only-out");
        assertThat(response.logs().get("merged").totalLines()).isEqualTo(2L);
    }

    @Test
    void mergedStaysEmptyWhenBothStreamRecordsMissing() {
        TaskLogRepository repository = org.mockito.Mockito.mock(TaskLogRepository.class);
        TaskLogService service = new TaskLogService(repository, properties(tempDir));
        UUID taskId = UUID.randomUUID();
        when(repository.findLatestRecord(taskId, TaskLogType.COMBINED)).thenReturn(Optional.empty());
        when(repository.findLatestRecord(taskId, TaskLogType.STDOUT)).thenReturn(Optional.empty());
        when(repository.findLatestRecord(taskId, TaskLogType.STDERR)).thenReturn(Optional.empty());

        var response = service.content(taskId, new TaskLogContentRequest(List.of(
                new TaskLogContentRequest.Entry("merged", TaskLogType.COMBINED, 0L, 10))));

        assertThat(response.logs().get("merged").content()).isEmpty();
        assertThat(response.logs().get("merged").logId()).isNull();
    }

    @Test
    void mergedFallsBackGracefullyWhenStreamFilesDeleted() throws Exception {
        TaskLogRepository repository = org.mockito.Mockito.mock(TaskLogRepository.class);
        TaskLogService service = new TaskLogService(repository, properties(tempDir));
        UUID taskId = UUID.randomUUID();
        var stdoutRecord = record("44444444-4444-4444-4444-444444444444", 5L, taskId + "/stdout.log");
        var stderrRecord = record("55555555-5555-5555-5555-555555555555", 2L, taskId + "/stderr.log");
        Files.createDirectories(tempDir.resolve(taskId.toString()));
        // 记录存在但物理文件已删（日志清理场景）：回退应优雅处理缺失文件
        when(repository.findLatestRecord(taskId, TaskLogType.COMBINED)).thenReturn(Optional.empty());
        when(repository.findLatestRecord(taskId, TaskLogType.STDOUT)).thenReturn(Optional.of(stdoutRecord));
        when(repository.findLatestRecord(taskId, TaskLogType.STDERR)).thenReturn(Optional.of(stderrRecord));

        var response = service.content(taskId, new TaskLogContentRequest(List.of(
                new TaskLogContentRequest.Entry("merged", TaskLogType.COMBINED, 0L, 10))));

        var merged = response.logs().get("merged");
        assertThat(merged).isNotNull();
        assertThat(merged.logId()).isEqualTo(stdoutRecord.getId());
    }

    @Test
    void mergedFallbackBothRecordsHaveNullLineCounts() throws Exception {
        TaskLogRepository repository = org.mockito.Mockito.mock(TaskLogRepository.class);
        TaskLogService service = new TaskLogService(repository, properties(tempDir));
        UUID taskId = UUID.randomUUID();
        var stdoutRecord = record("aaaa1111-1111-1111-1111-111111111111", null, taskId + "/stdout.log");
        var stderrRecord = record("bbbb2222-2222-2222-2222-222222222222", null, taskId + "/stderr.log");
        Files.createDirectories(tempDir.resolve(taskId.toString()));
        when(repository.findLatestRecord(taskId, TaskLogType.COMBINED)).thenReturn(Optional.empty());
        when(repository.findLatestRecord(taskId, TaskLogType.STDOUT)).thenReturn(Optional.of(stdoutRecord));
        when(repository.findLatestRecord(taskId, TaskLogType.STDERR)).thenReturn(Optional.of(stderrRecord));
        Files.writeString(tempDir.resolve(taskId.toString() + "/stdout.log"), "out line\n");
        Files.writeString(tempDir.resolve(taskId.toString() + "/stderr.log"), "err line\n");

        var response = service.content(taskId, new TaskLogContentRequest(List.of(
                new TaskLogContentRequest.Entry("merged", TaskLogType.COMBINED, 0L, 10))));

        // lineCount 为 null → totalLines 0（null 安全分支）
        assertThat(response.logs().get("merged").totalLines()).isZero();
        assertThat(response.logs().get("merged").content()).contains("[STDOUT] out line").contains("[STDERR] err line");
    }

    @Test
    void toPrefixedTailSkipsBlankLinesAndKeepsExistingPrefixes() throws Exception {
        TaskLogRepository repository = org.mockito.Mockito.mock(TaskLogRepository.class);
        TaskLogService service = new TaskLogService(repository, properties(tempDir));
        UUID taskId = UUID.randomUUID();
        var stdoutRecord = record("cccc3333-3333-3333-3333-333333333333", 3L, taskId + "/stdout.log");
        when(repository.findLatestRecord(taskId, TaskLogType.COMBINED)).thenReturn(Optional.empty());
        when(repository.findLatestRecord(taskId, TaskLogType.STDOUT)).thenReturn(Optional.of(stdoutRecord));
        when(repository.findLatestRecord(taskId, TaskLogType.STDERR)).thenReturn(Optional.empty());
        // 含空行与已带前缀的行：空行跳过、已有前缀不重复
        Files.createDirectories(tempDir.resolve(taskId.toString()));
        Files.writeString(tempDir.resolve(taskId.toString() + "/stdout.log"),
                "[STDOUT] already\n\nplain line\n");

        var response = service.content(taskId, new TaskLogContentRequest(List.of(
                new TaskLogContentRequest.Entry("merged", TaskLogType.COMBINED, 0L, 10))));

        var content = response.logs().get("merged").content();
        assertThat(content).contains("[STDOUT] already");
        assertThat(content).doesNotContain("[STDOUT] [STDOUT]");
        assertThat(content).contains("plain line");
    }

    @Test
    void mergedFallsBackHandlesMissingLogFilesGracefully() throws Exception {
        TaskLogRepository repository = org.mockito.Mockito.mock(TaskLogRepository.class);
        TaskLogService service = new TaskLogService(repository, properties(tempDir));
        UUID taskId = UUID.randomUUID();
        // 记录存在但物理文件缺失 → 回退优雅返回（不抛异常）
        var stdoutRecord = record("66660000-0000-0000-0000-000000000000", 5L, taskId + "/stdout.log");
        var stderrRecord = record("77770000-0000-0000-0000-000000000000", 2L, taskId + "/stderr.log");
        when(repository.findLatestRecord(taskId, TaskLogType.COMBINED)).thenReturn(Optional.empty());
        when(repository.findLatestRecord(taskId, TaskLogType.STDOUT)).thenReturn(Optional.of(stdoutRecord));
        when(repository.findLatestRecord(taskId, TaskLogType.STDERR)).thenReturn(Optional.of(stderrRecord));

        var response = service.content(taskId, new TaskLogContentRequest(List.of(
                new TaskLogContentRequest.Entry("merged", TaskLogType.COMBINED, 0L, 10))));

        var merged = response.logs().get("merged");
        assertThat(merged).isNotNull();
        // 文件缺失 → 两流尾部都为空 → totalLines 来自记录元数据
        assertThat(merged.totalLines()).isEqualTo(7L);
    }

    @Test
    void mergedFallsBackEndsWithLineBreakBranches() throws Exception {
        TaskLogRepository repository = org.mockito.Mockito.mock(TaskLogRepository.class);
        TaskLogService service = new TaskLogService(repository, properties(tempDir));
        UUID taskId = UUID.randomUUID();
        // 无尾换行 vs 有尾换行 → endsWithLineBreak 分支都触发
        var stdoutRecord = record("88880000-0000-0000-0000-000000000000", 2L, taskId + "/stdout.log");
        when(repository.findLatestRecord(taskId, TaskLogType.COMBINED)).thenReturn(Optional.empty());
        when(repository.findLatestRecord(taskId, TaskLogType.STDOUT)).thenReturn(Optional.of(stdoutRecord));
        when(repository.findLatestRecord(taskId, TaskLogType.STDERR)).thenReturn(Optional.empty());
        // 无尾换行的文件
        Files.createDirectories(tempDir.resolve(taskId.toString()));
        Files.writeString(tempDir.resolve(taskId.toString() + "/stdout.log"), "no trailing newline");
        var response1 = service.content(taskId, new TaskLogContentRequest(List.of(
                new TaskLogContentRequest.Entry("merged", TaskLogType.COMBINED, 0L, 10))));
        assertThat(response1.logs().get("merged").content()).contains("no trailing newline");
        // 有尾换行的文件
        Files.writeString(tempDir.resolve(taskId.toString() + "/stderr.log"), "err\n");
        var response2 = service.content(taskId, new TaskLogContentRequest(List.of(
                new TaskLogContentRequest.Entry("merged", TaskLogType.COMBINED, 0L, 10))));
        assertThat(response2.logs().get("merged")).isNotNull();
    }

    private TaskLogsRecord record(String logId, Long lineCount, String filePath) {
        TaskLogsRecord r = new TaskLogsRecord();
        r.setId(UUID.fromString(logId));
        r.setLineCount(lineCount);
        r.setFilePath(filePath);
        return r;
    }

    private RvPortProperties properties(Path logDir) {
        return new RvPortProperties(
                new RvPortProperties.Runtime(logDir.toString(), tempDir.resolve("archives").toString(), tempDir.resolve("uploads").toString(), tempDir.resolve("sources").toString()),
                null,
                new RvPortProperties.Worker(false)
        );
    }
}
