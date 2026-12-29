package cn.rvport.backend.worker;

import cn.rvport.backend.task.TaskErrorCode;
import java.util.Set;

public class TaskRetryPolicy {

    private static final Set<String> NON_RETRYABLE_CODES = Set.of(
            "REPORT_AI_BRIDGE_REQUEST_INVALID",
            "REPORT_AI_REVIEW_INPUT_TOO_LARGE", "REPORT_AI_BUDGET_EXHAUSTED", "REPORT_AI_OUTPUT_LIMIT_EXCEEDED",
            "REPORT_AI_REVIEW_INPUT_INVALID", "REPORT_AI_INDEX_INVALID",
            "REPORT_AI_INPUT_MODIFIED", "REPORT_AI_CONFIGURATION_CHANGED", "REPORT_AI_OUTPUT_INVALID",
            "REPORT_AI_REVIEW_INCOMPLETE", "REPORT_AI_EVIDENCE_INVALID", "REPORT_AI_READER_UNAVAILABLE",
            "REPORT_AI_SANDBOX_UNAVAILABLE", "REPORT_SOURCE_PATH_UNSAFE", "SOURCE_CONTENT_CHANGED",
            "SOURCE_INPUT_SUPERSEDED",
            "SOURCE_IMPORT_DIVERGED", "SOURCE_SUBMODULE_CONFIG_INVALID", "SOURCE_SUBMODULE_INPUT_REJECTED",
            "SOURCE_SUBMODULE_COMMIT_UNAVAILABLE", "SOURCE_SUBMODULE_AUTH_REQUIRED", "SOURCE_SUBMODULE_LIMIT_EXCEEDED",
            "SOURCE_BASELINE_PENDING",
            "SOURCE_VALIDATION_BASELINE_REQUIRED",
            "SOURCE_VALIDATION_SOURCE_MISMATCH", "SOURCE_VALIDATION_SUPERSEDED",
            "SOURCE_VALIDATION_PUBLICATION_INCOMPLETE", "BUILD_VALIDATION_IDENTITY_UNAVAILABLE",
            "TEST_BUILD_IDENTITY_MISMATCH", "TEST_WORKING_DIRECTORY_INVALID", "SOURCE_WORKSPACE_EDITING",
            "SOURCE_WORKSPACE_UNINITIALIZED",
            "SOURCE_MIGRATION_PUBLICATION_INVALID", "SOURCE_PAYLOAD_TOO_LARGE", "SOURCE_OBJECT_UNSUPPORTED",
            TaskErrorCode.HANDLER_NOT_FOUND,
            TaskErrorCode.INPUT_INVALID,
            TaskErrorCode.PROGRESS_INVALID,
            TaskErrorCode.CREDENTIAL_INVALID,
            TaskErrorCode.CREDENTIAL_NOT_FOUND,
            TaskErrorCode.CREDENTIAL_DECRYPT_FAILED,
            TaskErrorCode.RESOURCE_NOT_FOUND,
            TaskErrorCode.PROJECT_MISMATCH,
            TaskErrorCode.RESOURCE_DISABLED,
            TaskErrorCode.RESOURCE_STALE,
            TaskErrorCode.UNSUPPORTED_OPERATION,
            TaskErrorCode.REMOTE_COMMAND_FAILED,
            TaskErrorCode.REPORT_NO_CONFIRMED_INPUTS,
            TaskErrorCode.ANALYSIS_NON_RETRYABLE,
            TaskErrorCode.AI_MIGRATION_MODEL_NOT_CONFIGURED,
            TaskErrorCode.AI_MIGRATION_NO_ENTRIES,
            TaskErrorCode.AI_MIGRATION_OUTPUT_INVALID,
            TaskErrorCode.AI_MIGRATION_NOT_RETRYABLE,
            TaskErrorCode.AI_MIGRATION_REPORT_REQUIRED,
            TaskErrorCode.AI_MIGRATION_REPORT_STALE,
            // 构建验证：判定表产生的四类不可重试失败。AI_MIGRATION_VERIFY_INTERRUPTED 刻意不进本集合——
            // 容器中途被终止（429 类中断）无合同行，重跑可能成功（计划 Task 4 步骤 3）。
            TaskErrorCode.AI_MIGRATION_VERIFY_OUTPUT_INVALID,
            TaskErrorCode.AI_MIGRATION_VERIFY_TIMED_OUT,
            TaskErrorCode.AI_MIGRATION_VERIFY_RUN_NOT_SUCCEEDED,
            TaskErrorCode.AI_MIGRATION_VERIFY_WORKSPACE_UNAVAILABLE,
            // 零改动迁移发起即拒（修订 1）：资格由仓库谱系判定，重跑结果相同。
            TaskErrorCode.AI_MIGRATION_VERIFY_NOTHING_TO_VERIFY
    );

    public boolean shouldRetry(String errorCode) {
        return errorCode == null || !NON_RETRYABLE_CODES.contains(errorCode);
    }
    public boolean shouldRetry(String errorCode, Throwable failure) {
        if (failure instanceof cn.rvport.backend.kb.runtime.KbScanFailure kb) return kb.retryable();
        if (failure instanceof cn.rvport.backend.source.submodule.SubmoduleFailure submodule) return shouldRetry(errorCode) && submodule.retryable();
        if (failure instanceof cn.rvport.backend.task.TaskExecutionException
                && failure.getCause() instanceof cn.rvport.backend.report.review.ReportAiFailure source
                && "SOURCE_PREPARE".equals(source.diagnostics().get("phase")))
            return Boolean.TRUE.equals(source.diagnostics().get("retryable"));
        var execution=reportFailure(failure);
        return shouldRetry(errorCode) && (execution==null || execution.retryable() && execution.budgetAvailable());
    }
    static cn.rvport.backend.report.review.ReportAiExecutionFailure reportFailure(Throwable failure) {
        return failure instanceof cn.rvport.backend.task.TaskExecutionException
                && failure.getCause() instanceof cn.rvport.backend.report.review.ReportAiExecutionFailure execution?execution:null;
    }
}
