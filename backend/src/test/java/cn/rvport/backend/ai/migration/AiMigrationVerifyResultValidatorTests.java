package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;

import cn.rvport.backend.task.TaskErrorCode;
import cn.rvport.backend.worker.TaskRetryPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 构建验证结果校验器：计划 Task 4 判定表的表格化用例——每规则一例（DONE+PASS、DONE+PARTIAL、
 * verify_result.json 缺失/坏 JSON/FAIL 矛盾、FAIL: 前置类、FAIL: REFLOW-UNRESOLVED、
 * 无合同行可重试、timedOut、reflow rounds 5/6 边界、pi 断流尾行可重试中断、
 * 非 pi 形态 JSON 杂行仍不可重试），并钉住错误码规范化
 * （合同行原文不外泄为 errorCode）与重试语义（INTERRUPTED 可重试，其余不可重试）。
 */
class AiMigrationVerifyResultValidatorTests {

    /** T1 实测产物样例（rvport-verify-e2e case-t1，status=PASS）。 */
    private static final String T1_PASS_RESULT = """
            {
              "status": "PASS",
              "partial": false,
              "targets": [
                {
                  "name": "rc_mix",
                  "pathMode": "BENCHMARK_MISS",
                  "status": "PASS",
                  "caseStats": { "total": 6, "passed": 6, "failed": 0, "skipped": 0 },
                  "coverage": { "line": 100.0, "branch": 100.0 },
                  "artifacts": ["test/rc_mix/report.md", "test/rc_mix/coverage.txt", "test/rc_mix/run.log"],
                  "reflow": { "repaired": false, "reason": "", "files": [], "rounds": 0 }
                }
              ],
              "skipped": [],
              "scanResultUpdated": true
            }
            """;

    /** T5 部分验证形态：只验 DONE 条目，未完成条目进 skipped（spec §5.7 / 实测 T5 案例）。 */
    private static final String PARTIAL_RESULT = """
            {
              "status": "PARTIAL",
              "partial": true,
              "targets": [
                {
                  "name": "rc_mix",
                  "pathMode": "BENCHMARK_MISS",
                  "status": "PASS",
                  "caseStats": { "total": 6, "passed": 6, "failed": 0, "skipped": 0 },
                  "reflow": { "repaired": false, "reason": "", "files": [], "rounds": 0 }
                },
                {
                  "name": "crc32",
                  "pathMode": "BENCHMARK_HIT",
                  "status": "PASS",
                  "caseStats": { "total": 6, "passed": 3, "failed": 1, "skipped": 2 },
                  "reflow": { "repaired": true, "reason": "循环边界差一", "files": ["src/crc32.c"], "rounds": 2 }
                }
              ],
              "skipped": [ { "id": "finding:todo", "status": "TODO", "reason": "条目未完成，跳过验证" } ],
              "scanResultUpdated": false
            }
            """;

    /** json.status=FAIL 与 DONE 合同行矛盾（判定表：同样 OUTPUT_INVALID）。 */
    private static final String FAIL_STATUS_RESULT = """
            {
              "status": "FAIL",
              "partial": false,
              "targets": [
                {
                  "name": "rc_mix",
                  "pathMode": "BENCHMARK_MISS",
                  "status": "FAILED",
                  "caseStats": { "total": 6, "passed": 4, "failed": 2, "skipped": 0 },
                  "reflow": { "repaired": false, "reason": "", "files": [], "rounds": 0 }
                }
              ],
              "skipped": [],
              "scanResultUpdated": true
            }
            """;

    @TempDir
    Path workspace;

    final ObjectMapper mapper = new ObjectMapper();
    final TaskRetryPolicy retryPolicy = new TaskRetryPolicy();
    AiMigrationVerifyResultValidator validator;

    @BeforeEach
    void setUp() {
        validator = new AiMigrationVerifyResultValidator(mapper);
    }

    private Path writeResult(String json) throws IOException {
        Path file = workspace.resolve("verify_result.json");
        if (json != null) {
            Files.writeString(file, json, StandardCharsets.UTF_8);
        }
        return file;
    }

    private AiMigrationVerifyResultValidator.Verdict validate(boolean timedOut, String mergedOutput,
            String resultJson) throws IOException {
        return validator.validate(0, timedOut, mergedOutput, writeResult(resultJson));
    }

    @Test
    void doneContractWithPassResultSucceedsAndAggregatesCaseStats() throws Exception {
        var verdict = validate(false, "pi events...\nDONE", T1_PASS_RESULT);

        assertThat(verdict.success()).isTrue();
        assertThat(verdict.finalLine()).isEqualTo("DONE");
        assertThat(verdict.verifyStatus()).isEqualTo("PASS");
        assertThat(verdict.partial()).isFalse();
        assertThat(verdict.targetCount()).isEqualTo(1);
        assertThat(verdict.passedCases()).isEqualTo(6);
        assertThat(verdict.failedCases()).isZero();
        assertThat(verdict.skippedCases()).isZero();
        assertThat(verdict.roundsExceeded()).isFalse();
        assertThat(verdict.failureReason()).isNull();
    }

    @Test
    void doneContractWithPartialResultCarriesPartialFlagAndSkippedCases() throws Exception {
        var verdict = validate(false, "pi events...\nDONE", PARTIAL_RESULT);

        assertThat(verdict.success()).isTrue();
        assertThat(verdict.verifyStatus()).isEqualTo("PARTIAL");
        assertThat(verdict.partial()).isTrue();
        assertThat(verdict.targetCount()).isEqualTo(2);
        assertThat(verdict.passedCases()).isEqualTo(9);
        assertThat(verdict.failedCases()).isEqualTo(1);
        assertThat(verdict.skippedCases()).isEqualTo(2);
        assertThat(verdict.roundsExceeded()).isFalse();
    }

    @Test
    void doneContractWithoutResultFileFailsAsInvalidOutput() throws Exception {
        var verdict = validate(false, "DONE", null);

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.finalLine()).isEqualTo("DONE");
        assertThat(verdict.failureReason()).isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(verdict))
                .isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(verdict))).isFalse();
    }

    @Test
    void doneContractWithMalformedOrNonObjectResultFailsAsInvalidOutput() throws Exception {
        var malformed = validate(false, "DONE", "{ \"status\": \"PASS\",");
        var nonObject = validate(false, "DONE", "[1,2]");

        assertThat(malformed.success()).isFalse();
        assertThat(malformed.failureReason()).isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
        assertThat(nonObject.failureReason()).isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
        assertThat(retryPolicy.shouldRetry(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID)).isFalse();
    }

    @Test
    void doneContractWithFailStatusContradictsFinalLineAndFails() throws Exception {
        var verdict = validate(false, "pi events...\nDONE", FAIL_STATUS_RESULT);

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.finalLine()).isEqualTo("DONE");
        assertThat(verdict.failureReason()).isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
    }

    @Test
    void failContractLineKeepsOriginalReasonButNormalizesErrorCode() throws Exception {
        var verdict = validate(false, "pi events...\nFAIL: SCAN_RESULT_MISSING", null); // 结论文件缺失：测 stdout FAIL 分支本身

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.finalLine()).isEqualTo("FAIL: SCAN_RESULT_MISSING");
        // failureReason 保留合同行原文（技能合同出口），errorCode 经规范化收敛为注册常量
        assertThat(verdict.failureReason()).isEqualTo("FAIL: SCAN_RESULT_MISSING");
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(verdict))
                .isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(verdict))).isFalse();
    }

    @Test
    void failReflowUnresolvedNormalizesErrorCodeAndStaysNonRetryable() throws Exception {
        var verdict = validate(false, "FAIL: REFLOW-UNRESOLVED: rc_mix,crc32", null); // 结论文件缺失：测 stdout FAIL 分支本身

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.failureReason()).isEqualTo("FAIL: REFLOW-UNRESOLVED: rc_mix,crc32");
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(verdict))
                .isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(verdict))).isFalse();
    }

    @Test
    void missingOrBlankContractLineIsRetryableInterruption() throws Exception {
        // 429 类中断：容器被终止无合同行 → INTERRUPTED 刻意不进 NON_RETRYABLE_CODES（保持可重试）
        var blank = validate(false, "  \n \n", null); // 结论文件缺失：测 stdout 空白中断分支
        var nullOutput = validator.validate(0, false, null, Path.of("/nonexistent/verify_result.json"));

        assertThat(blank.success()).isFalse();
        assertThat(blank.finalLine()).isNull();
        assertThat(blank.failureReason()).isEqualTo("AI_MIGRATION_VERIFY_INTERRUPTED");
        assertThat(nullOutput.failureReason()).isEqualTo("AI_MIGRATION_VERIFY_INTERRUPTED");
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(blank))
                .isEqualTo("AI_MIGRATION_VERIFY_INTERRUPTED");
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(blank))).isTrue();
    }

    @Test
    void timedOutOverridesContractLineAndIsNonRetryable() throws Exception {
        var verdict = validate(true, "pi events...\nDONE", T1_PASS_RESULT);

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.failureReason()).isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_TIMED_OUT);
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(verdict))
                .isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_TIMED_OUT);
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(verdict))).isFalse();
    }

    @Test
    void reflowRoundsAboveLimitRaisesWarningWhileRunStillSucceeds() throws Exception {
        var verdict = validate(false, "DONE", T1_PASS_RESULT.replace("\"rounds\": 0", "\"rounds\": 6"));

        assertThat(verdict.success()).isTrue();
        assertThat(verdict.roundsExceeded()).isTrue();
    }

    @Test
    void reflowRoundsAtLimitDoesNotRaiseWarning() throws Exception {
        var verdict = validate(false, "DONE", T1_PASS_RESULT.replace("\"rounds\": 0", "\"rounds\": 5"));

        assertThat(verdict.success()).isTrue();
        assertThat(verdict.roundsExceeded()).isFalse();
    }

    @Test
    void trailingWhitespaceOnContractLineStillSatisfiesContract() throws Exception {
        // Task 3 审查 F3：合同行 strip 后判定，尾随空格不算破坏合同/不算 FAIL 原文漂移
        var done = validate(false, "pi events...\nDONE   ", T1_PASS_RESULT);
        var fail = validator.validate(0, false, "FAIL: SCAN_RESULT_MISSING  \n", Path.of("/nonexistent/verify_result.json")); // 结论文件缺失：测 stdout strip 分支

        assertThat(done.success()).isTrue();
        assertThat(done.finalLine()).isEqualTo("DONE");
        assertThat(fail.failureReason()).isEqualTo("FAIL: SCAN_RESULT_MISSING");
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(fail))
                .isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
    }

    @Test
    void unrecognizedFinalLineIsContractViolationNotRawErrorCode() throws Exception {
        // 非 DONE/FAIL: 的杂行：破坏输出合同 → OUTPUT_INVALID；原文留 failureReason 诊断，不外泄为 errorCode
        var verdict = validate(false, "pi events...\nI think I am done", null); // 结论文件缺失：测杂行分支

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.finalLine()).isEqualTo("I think I am done");
        assertThat(verdict.failureReason()).isEqualTo("I think I am done");
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(verdict))
                .isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(verdict))).isFalse();
    }

    @Test
    void exitCodeDoesNotOverrideDoneContractPerPlanTable() throws Exception {
        // 判定表仅由 timedOut/合同行/verify_result.json 驱动：DONE + 有效产物即成功
        //（exitCode 只作诊断上下文；无合同行的中断走 INTERRUPTED 分支）
        var verdict = validator.validate(137, false, "pi events...\nDONE", writeResult(T1_PASS_RESULT));

        assertThat(verdict.success()).isTrue();
    }

    @Test
    void truncatedPiEventStreamTailIsInterrupted() throws Exception {
        // 冒烟实测形态（rch-eco-tool-glm 断流）：pi 中途死，最后可见行是半截 ndjson 事件
        String tail = "{\"type\":\"message_update\",\"assistantMessageEvent\":{\"type\":\"toolcall_delta\",\"contentIndex\":1,\"delta\":\"{\\\"path\\\":\\\"/root/.pi/agent/skills/riscv-verify/SKILL.md\\\"}\"";
        var verdict = validate(false, "pi events...\n" + tail, null);

        assertThat(verdict.success()).isFalse();
        assertThat(AiMigrationVerifyResultValidator.INTERRUPTED.equals(verdict.failureReason())).isTrue();
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(verdict))
                .isEqualTo(AiMigrationVerifyResultValidator.INTERRUPTED);
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(verdict))).isTrue();
    }

    @Test
    void completeParsablePiEventLineIsAlsoInterrupted() throws Exception {
        // 单行完整可解析的 pi 事件行（readTree 成功主分支）：正常流不会以事件行收尾，
        // 能成为合同行即流被截断——同判可重试 INTERRUPTED
        var verdict = validate(false,
                "{\"type\":\"message_update\",\"assistantMessageEvent\":{\"type\":\"text_delta\",\"delta\":\"ok\"}}",
                null);

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.failureReason()).isEqualTo(AiMigrationVerifyResultValidator.INTERRUPTED);
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(verdict))
                .isEqualTo(AiMigrationVerifyResultValidator.INTERRUPTED);
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(verdict))).isTrue();
    }

    @Test
    void truncatedTypeJsonWithoutPiEventKeyStaysOutputInvalid() throws Exception {
        // {"type": 开头但截断且无 assistantMessageEvent 键（退化扫描 false）：fail-closed 走原杂行
        var verdict = validate(false, "...\n{\"type\":\"unknown_event\",\"payload\":\"half", null);

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.failureReason()).isEqualTo("{\"type\":\"unknown_event\",\"payload\":\"half");
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(verdict))
                .isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(verdict))).isFalse();
    }

    @Test
    void plainJsonJunkLineIsStillOutputInvalid() throws Exception {
        // 非 pi 事件形态的 JSON 杂行：fail-closed 语义保留——不命中 pi 断流分支，走原杂行判定
        // （failureReason 留原文诊断，errorCode 收敛 OUTPUT_INVALID 不可重试，同既有杂行用例）
        var verdict = validate(false, "...\n{\"foo\":1}", null);

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.failureReason()).isEqualTo("{\"foo\":1}");
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(verdict))
                .isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(verdict))).isFalse();
    }

    @Test
    void interruptedFinalLineTruncatedTo200CharsInSummary() throws Exception {
        // 300 字符 pi 事件行：summary.finalLine 截到 200 字符以内（判定表：记前 200 字符）
        StringBuilder line = new StringBuilder("{\"type\":\"message_update\",\"assistantMessageEvent\":{");
        while (line.length() < 300) {
            line.append("\"k\":\"v\",");
        }
        line.setLength(300);
        var verdict = validate(false, "pi events...\n" + line, null);

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.finalLine()).isNotNull();
        assertThat(verdict.finalLine().length()).isLessThanOrEqualTo(200);
        assertThat(verdict.failureReason()).isEqualTo(AiMigrationVerifyResultValidator.INTERRUPTED);
    }

    @Test
    void doneContractWithNullStatusNodeFailsAsInvalidOutput() throws Exception {
        // status 键显式 JSON null：与缺失同判 OUTPUT_INVALID（statusNode.isNull 分支）
        var verdict = validate(false, "DONE", "{\"status\": null}");

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.failureReason()).isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
    }

    @Test
    void doneContractWithNonObjectCaseStatsSkipsAggregation() throws Exception {
        // caseStats 非 JSON object（如数组）：不参与聚合，target 仍计数、判定不炸（caseStats.isObject 分支）
        var json = """
                {
                  "status": "PASS",
                  "partial": false,
                  "targets": [
                    { "name": "a", "caseStats": [1, 2], "reflow": { "rounds": 0 } },
                    { "name": "b", "reflow": { "rounds": 1 } }
                  ],
                  "skipped": [],
                  "scanResultUpdated": true
                }
                """;
        var verdict = validate(false, "DONE", json);

        assertThat(verdict.success()).isTrue();
        assertThat(verdict.targetCount()).isEqualTo(2);
        assertThat(verdict.passedCases()).isZero();
        assertThat(verdict.failedCases()).isZero();
        assertThat(verdict.skippedCases()).isZero();
    }

    @Test
    void nullResultFilePathAndOversizedFileBothFailAsInvalidOutput() throws Exception {
        // resultFile=null（DONE 但运行时未拼出路径）→ OUTPUT_INVALID（null 分支）
        var nullPath = validator.validate(0, false, "DONE", null);
        assertThat(nullPath.success()).isFalse();
        assertThat(nullPath.failureReason()).isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);

        // 超大 verify_result.json（>32MB 护栏）→ OUTPUT_INVALID（size 超限分支），不读入内存
        Path huge = writeResult(T1_PASS_RESULT);
        try (var out = new java.io.RandomAccessFile(huge.toFile(), "rw").getChannel()) {
            out.truncate(0);
            out.position(0);
            out.write(StandardCharsets.UTF_8.encode("{\"status\":\"PASS\",\"pad\":\""));
            out.position(out.size());
            byte[] chunk = new byte[1024 * 1024];
            java.util.Arrays.fill(chunk, (byte) 'x');
            for (int i = 0; i < 33; i++) {
                out.write(java.nio.ByteBuffer.wrap(chunk));
            }
            out.write(StandardCharsets.UTF_8.encode("\"}"));
        }
        var oversized = validator.validate(0, false, "DONE", huge);
        assertThat(oversized.success()).isFalse();
        assertThat(oversized.failureReason()).isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
    }

    @Test
    void toolExecutionEndTailIsRetryableInterruption() throws Exception {
        // 服务器冒烟实测形态：stdout 尾行为 tool_execution_end 事件（无 assistantMessageEvent 字段）
        var tail = "{\"type\":\"tool_execution_end\",\"toolCallId\":\"call_abc\",\"toolName\":\"read\",\"result\":{}}";
        var verdict = validator.validate(0, false, "pi events...\n" + tail, null);

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.failureReason()).isEqualTo("AI_MIGRATION_VERIFY_INTERRUPTED");
        assertThat(AiMigrationVerifyResultValidator.errorCodeOf(verdict))
                .isEqualTo("AI_MIGRATION_VERIFY_INTERRUPTED");
        assertThat(retryPolicy.shouldRetry(AiMigrationVerifyResultValidator.errorCodeOf(verdict))).isTrue();
    }

    @Test
    void toolCallDeltaTailIsRetryableInterruption() throws Exception {
        var tail = "{\"type\":\"message_update\",\"assistantMessageEvent\":{\"type\":\"toolcall_delta\",\"delta\":\"{\\\"path\\\":\\\"x\\\"}\"}";
        var verdict = validator.validate(0, false, "pi events...\n" + tail, null);

        assertThat(verdict.failureReason()).isEqualTo("AI_MIGRATION_VERIFY_INTERRUPTED");
    }

    @Test
    void plainJsonObjectTailIsStillContractViolation() throws Exception {
        // 普通非 pi 事件形态 JSON 杂行（无 toolCallId/toolName/assistantMessageEvent）不误判
        var verdict = validator.validate(0, false, "...\n{\"status\":\"whatever\"}", null);

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.failureReason()).isNotEqualTo("AI_MIGRATION_VERIFY_INTERRUPTED");
    }

    @Test
    void judgeDoneAggregatesMultipleTargetsAndSkipsMissingCaseStats() throws Exception {
        // judgeDone 分支补测：多 target 聚合 + caseStats 缺失/非对象跳过 + reflow 缺省 0 轮
        var multi = """
                {
                  "status": "PASS",
                  "partial": false,
                  "targets": [
                    {
                      "name": "a",
                      "caseStats": { "total": 3, "passed": 2, "failed": 1, "skipped": 0 },
                      "reflow": { "rounds": 2 }
                    },
                    { "name": "no-stats" },
                    { "name": "bad-stats", "caseStats": "not-an-object" }
                  ],
                  "skipped": []
                }
                """;
        var verdict = validate(false, "DONE", multi);

        assertThat(verdict.success()).isTrue();
        assertThat(verdict.targetCount()).isEqualTo(3);
        assertThat(verdict.passedCases()).isEqualTo(2);
        assertThat(verdict.failedCases()).isEqualTo(1);
        assertThat(verdict.skippedCases()).isZero();
        assertThat(verdict.roundsExceeded()).isFalse();
    }

    @Test
    void judgeDoneFromConclusionSkipsMissingCaseStatsAndFlagsRounds() throws Exception {
        // 结论文件主通道同分支：caseStats 缺失聚合为 0、多 target reflow 超 5 轮告警
        var multi = """
                {
                  "status": "PASS",
                  "partial": true,
                  "targets": [
                    { "name": "a", "caseStats": { "total": 1, "passed": 1, "failed": 0, "skipped": 0 },
                      "reflow": { "rounds": 6 } },
                    { "name": "b" }
                  ],
                  "skipped": []
                }
                """;
        var verdict = validate(false, "garbage tail line", multi);

        assertThat(verdict.success()).isTrue();
        assertThat(verdict.verifyStatus()).isEqualTo("PASS");
        assertThat(verdict.partial()).isTrue();
        assertThat(verdict.targetCount()).isEqualTo(2);
        assertThat(verdict.passedCases()).isEqualTo(1);
        assertThat(verdict.failedCases()).isZero();
        assertThat(verdict.roundsExceeded()).isTrue();
    }

    @Test
    void judgeDoneWithNullStatusNodeFailsAsInvalidOutput() throws Exception {
        // status 键存在但为 JSON null → status=null → 非 PASS/PARTIAL → OUTPUT_INVALID
        var verdict = validate(false, "DONE", "{ \"status\": null, \"targets\": [] }");

        assertThat(verdict.success()).isFalse();
        assertThat(verdict.failureReason()).isEqualTo(TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
    }

    @Test
    void truncatedPiStreamFallsBackToMarkerScanOnEachEventType() throws Exception {
        // 退化扫描分支：半截 JSON 时按原文键名扫描——toolCallId/toolName/assistantMessageEvent
        // 三类键各自命中 INTERRUPTED
        var byToolCallId = validate(false,
                "...\n{\"type\":\"tool_execution_start\",\"toolCallId\":\"call_1\",\"toolNa", null);
        var byToolName = validate(false,
                "...\n{\"type\":\"tool_execution_start\",\"toolName\":\"rea", null);
        var byAssistant = validate(false,
                "...\n{\"type\":\"message_update\",\"assistantMessageEvent\":{", null);

        assertThat(byToolCallId.failureReason()).isEqualTo("AI_MIGRATION_VERIFY_INTERRUPTED");
        assertThat(byToolName.failureReason()).isEqualTo("AI_MIGRATION_VERIFY_INTERRUPTED");
        assertThat(byAssistant.failureReason()).isEqualTo("AI_MIGRATION_VERIFY_INTERRUPTED");
    }

    @Test
    void truncatedPiStreamScannerCoversNullPrefixAndMarkerFallback() {
        // 私有扫描器分支直测：null 行、非 {"type": 前缀、完整 JSON 无 pi 键、半截 JSON 键扫描
        Boolean nullLine = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                validator, "isTruncatedPiStream", (String) null);
        Boolean nonJsonPrefix = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                validator, "isTruncatedPiStream", "DONE");
        Boolean completeNoKey = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                validator, "isTruncatedPiStream", "{\"type\":\"unknown\"}");
        Boolean completeWithToolName = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                validator, "isTruncatedPiStream", "{\"type\":\"tool_execution_end\",\"toolName\":\"read\"}");
        Boolean truncatedWithToolName = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                validator, "isTruncatedPiStream", "{\"type\":\"tool_execution_end\",\"toolName\":\"rea");
        Boolean truncatedNoKey = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                validator, "isTruncatedPiStream", "{\"type\":\"half\"");

        assertThat(nullLine).isFalse();
        assertThat(nonJsonPrefix).isFalse();
        assertThat(completeNoKey).isFalse();
        assertThat(completeWithToolName).isTrue();
        assertThat(truncatedWithToolName).isTrue();
        assertThat(truncatedNoKey).isFalse();
    }
}
