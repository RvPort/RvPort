package cn.rvport.backend.kb.runtime;

import cn.rvport.backend.task.TaskExecutionException;
import cn.rvport.backend.worker.TaskExecutionContext;
import cn.rvport.backend.kb.KbScanView;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** KB 独立失败合同；只接受白名单事实，不透传子进程文本或异常消息。 */
public final class KbScanFailure extends TaskExecutionException {
    private final Map<String, Object> diagnostic;
    private final boolean retryable;
    private static final Set<String> STAGES = Set.of("cli", "context", "workspace", "knowledge", "frontend",
            "normalizer", "analyzer", "detector", "classifier", "assessor", "projector", "unknown");

    KbScanFailure(String code, Map<String, Object> diagnostic, boolean retryable) {
        super(code, messages(code)[0], null);
        this.diagnostic = diagnostic;
        this.retryable = retryable;
    }
    public Map<String, Object> diagnostics() { return new LinkedHashMap<>(diagnostic); }
    void addFacts(Map<String,Object> facts) { diagnostic.putAll(facts); }
    public boolean retryable() { return retryable; }

    static KbScanFailure create(String code, String phase, TaskExecutionContext context, KbScanView run,
            UUID tool, Integer exit, boolean timeout, long elapsed, int memory, int seconds,
            List<JsonNode> records, String diagnosticStatus, boolean truncated, boolean incomplete, boolean retryable) {
        var failure = records.stream().filter(row -> "FATAL".equals(row.path("severity").asText())).findFirst().orElse(null);
        if (code == null) code = timeout ? "KB_SCAN_TIMEOUT" : classify(exit, failure);
        var data = new LinkedHashMap<String, Object>();
        data.put("schemaVersion", "kb-failure-v1");
        data.put("diagnosticId", UUID.randomUUID());
        data.put("projectId", run.projectId()); data.put("taskId", context.task().id());
        data.put("attemptId", context.attemptId()); data.put("attemptNumber", context.task().retryCount() + 1);
        data.put("scanId", run.id()); data.put("toolRunId", tool); data.put("sourceRevisionId", run.sourceRevisionId());
        var plan = run.executionContext() == null ? null : run.executionContext().inputPlan();
        if (plan != null) {
            data.put("sourceDigest", plan.sourceDigest());
            data.put("inputDigest", plan.originalInputDigest());
            String rule = plan.identity().ruleVersion();
            if (rule.matches("[a-zA-Z0-9_.:@-]{1,128}")) data.put("ruleVersion", rule);
        }
        data.put("reasonCode", code); data.put("phase", phase); data.put("exitCode", exit);
        data.put("timedOut", timeout); data.put("elapsedMs", elapsed); data.put("configuredMemoryLimitMib", memory);
        data.put("timeoutSeconds", seconds); data.put("resultAvailable", false);
        data.put("diagnosticStatus", diagnosticStatus); data.put("outputTruncated", truncated || records.stream().anyMatch(row -> row.path("truncated").asBoolean(false)));
        data.put("diagnosticIncomplete", incomplete || records.stream().anyMatch(row -> row.path("diagnosticIncomplete").asBoolean(false)));
        data.put("evidenceSource", failure == null ? "PROCESS_OBSERVATION" : "TOOL_PROTOCOL");
        if (failure != null) {
            String stage = failure.path("stage").asText();
            data.put("toolStage", STAGES.contains(stage) ? stage : "unknown");
            String toolCode = failure.path("code").asText();
            data.put("toolDiagnosticCode", Set.of("pipeline.memory-budget-exceeded", "input-invalid", "rules-invalid",
                    "frontend-failed", "output-write-failed", "internal-error").contains(toolCode) ? toolCode : "unknown");
            String exception = failure.path("exceptionType").asText();
            if (Set.of("MemoryError", "OSError", "ValueError", "OTHER").contains(exception)) data.put("exceptionType", exception);
            numeric(data, "processedFiles", failure.path("processedFiles"));
            numeric(data, "totalFiles", failure.path("totalFiles"));
            String file = failure.path("lastObservedFile").asText("");
            if (file.length() <= 512 && file.matches("[\\p{L}\\p{N}_./ -]+") && !file.startsWith("/")
                    && !java.util.Arrays.asList(file.split("/")).contains("..")) data.put("lastObservedFile", file);
        }
        JsonNode limits = records.stream().filter(row -> row.path("memory").isObject()).findFirst().orElse(null);
        if (limits != null) {
            JsonNode applied = limits.path("memory").path("applied");
            if (applied.isBoolean()) data.put("memoryLimitApplied", applied.asBoolean());
            numeric(data, "effectiveAddressSpaceLimitBytes", limits.path("memory").path("effectiveAddressSpaceLimitBytes"));
        }
        data.put("message", messages(code)[0]); data.put("message_en", messages(code)[1]);
        data.put("suggestion", "请根据原因检查扫描输入、运行环境及资源预算，调整后重新发起任务。");
        data.put("suggestion_en", "Check scan inputs, runtime environment and resource limits, then start a new task after adjustment.");
        data.put("retryable", retryable); data.put("retryScheduled", null); data.put("retryDecisionReason", "PENDING");
        return new KbScanFailure(code, data, retryable);
    }

    void persistenceIncomplete() { diagnostic.put("diagnosticPersistence", "PARTIAL"); }

    private static void numeric(Map<String, Object> data, String key, JsonNode value) {
        if (value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0) data.put(key, value.longValue());
    }

    private static String classify(Integer exit, JsonNode failure) {
        if (failure != null) {
            return switch (failure.path("code").asText()) {
                case "pipeline.memory-budget-exceeded" -> "ANALYSIS_MEMORY_BUDGET_EXCEEDED";
                case "input-invalid" -> "KB_SCAN_INPUT_INVALID";
                case "rules-invalid" -> "KB_SCAN_RULES_INVALID";
                case "output-write-failed" -> "KB_SCAN_RESULT_INVALID";
                default -> "ANALYSIS_PROCESS_FAILED";
            };
        }
        return exit != null && exit >= 128 ? "ANALYSIS_PROCESS_TERMINATED" : "ANALYSIS_PROCESS_FAILED";
    }

    private static String[] messages(String code) {
        return switch (code) {
            case "ANALYSIS_MEMORY_BUDGET_EXCEEDED" -> new String[]{"扫描发生内存分配失败，本次未发布结果。", "The scan encountered a memory allocation failure; no result was published."};
            case "KB_SCAN_TIMEOUT" -> new String[]{"扫描超过配置的执行时限，本次未发布结果。", "The scan exceeded its configured execution deadline; no result was published."};
            case "KB_SCAN_START_FAILED" -> new String[]{"扫描进程无法启动，请检查工具运行环境。", "The scanner could not start; check the runtime environment."};
            case "KB_SCAN_INPUT_INVALID" -> new String[]{"扫描输入或预算配置无效。", "Scan input or budget configuration is invalid."};
            case "KB_SCAN_RULES_INVALID" -> new String[]{"扫描规则无效或不可用。", "Scan rules are invalid or unavailable."};
            case "KB_SCAN_RESULT_MISSING" -> new String[]{"扫描进程未生成必需的结果文件。", "The scanner did not generate the required result file."};
            case "KB_SCAN_RESULT_TOO_LARGE" -> new String[]{"扫描结果超过配置的导入大小限制。", "The scan result exceeds the configured import size limit."};
            case "KB_SCAN_RESULT_INVALID" -> new String[]{"扫描结果格式或版本不合法。", "The scan result format or version is invalid."};
            case "KB_SCAN_RESULT_IMPORT_FAILED" -> new String[]{"扫描结果导入失败，本次未发布结果。", "Scan result import failed; no result was published."};
            case "ANALYSIS_PROCESS_TERMINATED" -> new String[]{"扫描进程异常终止，现有证据不能确定终止原因。", "The scanner terminated abnormally; available evidence cannot establish the cause."};
            default -> new String[]{"扫描执行失败，请查看本次执行的诊断摘要。", "The scan failed; inspect this attempt's diagnostic summary."};
        };
    }
}
