package cn.rvport.backend.ai.migration;

import cn.rvport.backend.task.TaskErrorCode;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;

/**
 * 构建验证结果校验器（计划 Task 4，spec 2026-12-07 §5.7 + 实测盲区）：
 * 输入容器退出结果（timedOut/mergedOutput）与 output/verify/verify_result.json，
 * 输出 {@link Verdict} 供 {@link AiMigrationVerifyRuntime} 驱动终态回写。
 *
 * <p>判定表（逐字实现 brief，修订：结论文件优先——stdout 缓冲截断不再吞掉真实结论）：
 * <pre>
 * verify_result.json 可解析且 status ∈ {PASS, PARTIAL}  → SUCCEEDED（**权威通道**，stdout 尾行形态不参与判定；
 *                                                        roundsExceeded = 任一 target.reflow.rounds > 5）
 *   （否则按 stdout 合同行判定：）
 * contractLine = mergedOutput 逆序最后一个非空行（strip 后判定，尾随空格不算 FAIL——Task 3 审查 F3）
 * timedOut                                       → FAILED / AI_MIGRATION_VERIFY_TIMED_OUT（不可重试）
 * contractLine == null                           → FAILED / AI_MIGRATION_VERIFY_INTERRUPTED（可重试，不进 NON_RETRYABLE）
 * contractLine == "DONE"：json 缺失/坏 JSON/status=FAIL
 *                                                → FAILED / AI_MIGRATION_VERIFY_OUTPUT_INVALID（不可重试）
 * contractLine startsWith "FAIL:"                → FAILED / AI_MIGRATION_VERIFY_OUTPUT_INVALID（不可重试，
 *                                                  failureReason 保留合同行原文；前置类/REFLOW 类重跑结果相同）
 * 其余杂行                                       → FAILED / AI_MIGRATION_VERIFY_OUTPUT_INVALID（破坏输出合同）
 * 杂行为 pi 事件流形态（可解析 JSON 且含 assistantMessageEvent / toolCallId / toolName）
 *                                                → FAILED / AI_MIGRATION_VERIFY_INTERRUPTED（可重试，
 *                                                  summary.finalLine 记前 200 字符——端点断流场景）
 * </pre>
 *
 * <p>错误码规范化（Task 3 审查 F2）：agent 输出的任意原文不直接作为 errorCode 外泄进任务
 * error 字段——运行时用 {@link #errorCodeOf(Verdict)} 取注册过的 TaskErrorCode 合法形态；
 * 原文保留在 {@code failureReason} 供 summary 展示与排障。
 */
public final class AiMigrationVerifyResultValidator {

    /** 可重试中断码（刻意不注册进 TaskRetryPolicy.NON_RETRYABLE_CODES——保持可重试）。 */
    public static final String INTERRUPTED = "AI_MIGRATION_VERIFY_INTERRUPTED";

    /** 技能侧合同 5 轮回流上限；json 出现 &gt;5 视为上限失守，进 summary 告警（实测盲区防御）。 */
    static final int REFLOW_ROUNDS_LIMIT = 5;

    /** summary.finalLine 截断上限：pi 断流事件行可能极长，摘要只记前 200 字符。 */
    static final int SUMMARY_FINAL_LINE_MAX = 200;

    /** verify_result.json 大小护栏（同 Runtime 先行版 32MB）。 */
    private static final long MAX_RESULT_BYTES = 32L * 1024 * 1024;

    private final ObjectMapper mapper;

    public AiMigrationVerifyResultValidator(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 判定结论。success=true 时 verifyStatus/partial/targetCount/用例统计/roundsExceeded 有效
     * （Runtime 据此写 SUCCEEDED summary）；失败时 failureReason 承载判定原因
     * （FAIL 合同行时为原文，其余为 AI_MIGRATION_VERIFY_* 语义标记），errorCodeOf 给出对外错误码。
     * pi 断流中断分支的 finalLine 是截断值（前 {@value #SUMMARY_FINAL_LINE_MAX} 字符），供 summary 展示。
     */
    public record Verdict(boolean success, String finalLine, String verifyStatus, boolean partial,
            int targetCount, int passedCases, int failedCases, int skippedCases,
            boolean roundsExceeded, String failureReason) {
    }

    public Verdict validate(int exitCode, boolean timedOut, String mergedOutput, Path verifyResultJson) {
        // 超时是硬事实（容器超时=执行不完整），不被结论文件覆盖：timedOut 分支保持最前
        if (timedOut) {
            String timeoutLine = contractLine(mergedOutput);
            return new Verdict(false, truncate(timeoutLine, SUMMARY_FINAL_LINE_MAX), null, false, 0, 0, 0, 0, false,
                    TaskErrorCode.AI_MIGRATION_VERIFY_TIMED_OUT);
        }
        // 结构化结论文件优先于 stdout 尾行（spec §5.7 主通道）：stdout 是 pi --mode json 事件流+人类可读
        // 叙述的混合体，事件流超 stdout 缓冲被截断时 DONE 合同行不可见——此时结论文件是唯一可信权威。
        // 存在且可解析且 status ∈ {PASS, PARTIAL} → 无论 stdout 尾行形态（杂行/截断/缺 DONE）一律成功。
        JsonNode conclusion = readVerifyResult(verifyResultJson);
        String conclusionStatus = conclusion == null ? null
                : conclusion.path("status").asText(null);
        if ("PASS".equals(conclusionStatus) || "PARTIAL".equals(conclusionStatus)) {
            return judgeDoneFromConclusion(conclusion, conclusionStatus);
        }
        String finalLine = contractLine(mergedOutput);
        if (finalLine == null) {
            // 容器被中途终止（429 类中断重跑场景）：无合同行不可判成功；可重试
            return new Verdict(false, null, null, false, 0, 0, 0, 0, false, INTERRUPTED);
        }
        if ("DONE".equals(finalLine)) {
            // stdout 说 DONE 但结论文件缺失/坏 JSON/status=FAIL/非 PASS|PARTIAL → 结论文件矛盾，不可重试
            return judgeDone(finalLine, verifyResultJson);
        }
        // 端点断流（冒烟实测 rch-eco-tool-glm）：pi 进程中途死，stdout 最后可见行是半截 pi
        // ndjson 事件——形态上属可解析 JSON 且含 assistantMessageEvent（截断时解析失败则退化为
        // 原文标记扫描）。此类断流重跑可恢复，判可重试 INTERRUPTED 而非 OUTPUT_INVALID。
        if (isTruncatedPiStream(finalLine)) {
            return new Verdict(false, truncate(finalLine, SUMMARY_FINAL_LINE_MAX),
                    null, false, 0, 0, 0, 0, false, INTERRUPTED);
        }
        // FAIL: 前置类（SCAN_RESULT_MISSING/NO_VERIFIABLE_ENTRIES）与 REFLOW-UNRESOLVED 均不可重试：
        // 前置失败重跑结果相同；REFLOW-UNRESOLVED 已经过 5 轮修复尝试。原文留 failureReason，
        // errorCode 统一收敛为注册常量（Task 3 审查 F2）。
        // 非 DONE/FAIL: 的杂行同样合同破坏：原文留诊断、错误码走注册形态。
        return new Verdict(false, finalLine, null, false, 0, 0, 0, 0, false, finalLine);
    }

    /** 从已解析的结论 JSON（PASS/PARTIAL 已验）聚合 Verdict；rounds>5 触发 roundsExceeded 告警。 */
    private Verdict judgeDoneFromConclusion(JsonNode verifyResult, String status) {
        boolean partial = verifyResult.path("partial").asBoolean(false);
        int targetCount = 0;
        int passed = 0;
        int failed = 0;
        int skipped = 0;
        boolean roundsExceeded = false;
        for (JsonNode target : verifyResult.path("targets")) {
            targetCount++;
            JsonNode caseStats = target.get("caseStats");
            if (caseStats != null && caseStats.isObject()) {
                passed += caseStats.path("passed").asInt(0);
                failed += caseStats.path("failed").asInt(0);
                skipped += caseStats.path("skipped").asInt(0);
            }
            if (target.path("reflow").path("rounds").asInt(0) > REFLOW_ROUNDS_LIMIT) {
                roundsExceeded = true;
            }
        }
        return new Verdict(true, "DONE", status, partial, targetCount, passed, failed, skipped,
                roundsExceeded, null);
    }

    /**
     * DONE 合同分支：stdout 说 DONE 但结论文件缺失/坏 JSON/status=FAIL 或杂值（与 DONE 矛盾），
     * 或 status ∈ {PASS, PARTIAL}——后者在 validate 主通道（judgeDoneFromConclusion）已判成功，
     * 到达此方法时该形态不可复现；统一收敛为不可重试 OUTPUT_INVALID。
     */
    private Verdict judgeDone(String finalLine, Path verifyResultJson) {
        return new Verdict(false, finalLine, null, false, 0, 0, 0, 0, false,
                TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID);
    }

    /**
     * 运行时抛 TaskExecutionException 用的 errorCode：Verdict.failureReason 若已是注册常量
     * （OUTPUT_INVALID/TIMED_OUT/INTERRUPTED）原样返回；FAIL/杂行原文收敛为 OUTPUT_INVALID
     * （TaskErrorCode 合法形态，任意 agent 原文不外泄进任务 error 字段——Task 3 审查 F2）。
     */
    public static String errorCodeOf(Verdict verdict) {
        String reason = verdict.failureReason();
        if (INTERRUPTED.equals(reason)
                || TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID.equals(reason)
                || TaskErrorCode.AI_MIGRATION_VERIFY_TIMED_OUT.equals(reason)) {
            return reason;
        }
        return TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID;
    }

    /**
     * pi 断流尾行形态：行首为 pi ndjson 事件标记 {@code {"type":}，且 JSON 可解析并含
     * {@code assistantMessageEvent} 字段（pi 事件专属键，非 pi 形态的 JSON 杂行不命中）。
     * 完整 pi 事件行必然出现在 DONE 之前（正常流不会以事件行收尾）——能成为合同行说明流被
     * 截断。半截事件解析失败时退化为原文标记扫描（{@code "type":"..."} 前缀 + 事件键名），
     * 任何异常/不匹配返回 false，fail-closed 走原杂行 OUTPUT_INVALID。
     */
    private boolean isTruncatedPiStream(String line) {
        if (line == null || !line.startsWith("{\"type\":")) {
            return false;
        }
        try {
            JsonNode tree = mapper.readTree(line);
            // pi 事件流全形态：assistantMessageEvent（assistant 消息类）或
            // toolCallId/toolName（工具执行类，如 tool_execution_end）——输出截断吞掉
            // DONE 合同行时，尾部残行是这两类之一（冒烟实测两种都出现过）
            return tree.has("assistantMessageEvent") || tree.has("toolCallId") || tree.has("toolName");
        } catch (JacksonException truncated) {
            // 半截 JSON 本就解析不完整（冒烟实测形态）：退化为原文标记扫描，仍要求
            // pi 专属事件键在场，普通 JSON 杂行（{"foo":1}）不误判
            return line.contains("\"assistantMessageEvent\"")
                    || line.contains("\"toolCallId\"") || line.contains("\"toolName\"");
        }
    }

    /** 超长截断到 maxChars；summary.finalLine 即截断值（javadoc 判定表已注明）。 */
    private static String truncate(String line, int maxChars) {
        return line.length() <= maxChars ? line : line.substring(0, maxChars);
    }

    /** mergedOutput 逆序找最后一个非空行（输出合同行）；strip 后判定，全空输出返回 null。 */
    private static String contractLine(String mergedOutput) {
        if (mergedOutput == null) {
            return null;
        }
        return mergedOutput.lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .reduce((first, second) -> second)
                .orElse(null);
    }

    /** 读 verify_result.json；缺失/非普通文件/超大/坏 JSON/非 JSON 对象返回 null（→ OUTPUT_INVALID）。 */
    private JsonNode readVerifyResult(Path resultFile) {
        try {
            if (resultFile == null
                    || !Files.isRegularFile(resultFile, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(resultFile) > MAX_RESULT_BYTES) {
                return null;
            }
            JsonNode root = mapper.readTree(Files.readString(resultFile, StandardCharsets.UTF_8));
            return root.isObject() ? root : null;
        } catch (IOException malformed) {
            return null;
        }
    }
}
