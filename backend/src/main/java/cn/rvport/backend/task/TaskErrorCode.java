package cn.rvport.backend.task;

public final class TaskErrorCode {

    public static final String HANDLER_NOT_FOUND = "TASK_HANDLER_NOT_FOUND";
    public static final String RUNNING_CANCEL_NOT_SUPPORTED = "RUNNING_CANCEL_NOT_SUPPORTED";
    public static final String HANDLER_FAILED = "TASK_HANDLER_FAILED";
    public static final String INPUT_INVALID = "TASK_INPUT_INVALID";
    public static final String PROGRESS_INVALID = "TASK_PROGRESS_INVALID";
    public static final String LOG_WRITE_FAILED = "TASK_LOG_WRITE_FAILED";
    public static final String CREDENTIAL_INVALID = "TASK_CREDENTIAL_INVALID";
    public static final String CREDENTIAL_NOT_FOUND = "TASK_CREDENTIAL_NOT_FOUND";
    public static final String CREDENTIAL_DECRYPT_FAILED = "TASK_CREDENTIAL_DECRYPT_FAILED";
    public static final String RESOURCE_NOT_FOUND = "TASK_RESOURCE_NOT_FOUND";
    public static final String PROJECT_MISMATCH = "TASK_PROJECT_MISMATCH";
    public static final String RESOURCE_DISABLED = "TASK_RESOURCE_DISABLED";
    public static final String RESOURCE_STALE = "TASK_RESOURCE_STALE";
    public static final String UNSUPPORTED_OPERATION = "TASK_UNSUPPORTED_OPERATION";
    public static final String REMOTE_COMMAND_FAILED = "TASK_REMOTE_COMMAND_FAILED";
    public static final String REPORT_NO_CONFIRMED_INPUTS = "REPORT_NO_CONFIRMED_INPUTS";
    public static final String WORKER_LOST = "WORKER_LOST";
    public static final String DELIVERY_EXHAUSTED = "TASK_DELIVERY_EXHAUSTED";
    public static final String ANALYSIS_NON_RETRYABLE = "ANALYSIS_NON_RETRYABLE";
    public static final String ANALYSIS_RETRYABLE_RESOURCE = "ANALYSIS_RETRYABLE_RESOURCE";
    public static final String AI_MIGRATION_MODEL_NOT_CONFIGURED = "AI_MIGRATION_MODEL_NOT_CONFIGURED";
    public static final String AI_MIGRATION_NO_ENTRIES = "AI_MIGRATION_NO_ENTRIES";
    public static final String AI_MIGRATION_OUTPUT_INVALID = "AI_MIGRATION_OUTPUT_INVALID";
    public static final String AI_MIGRATION_REPORT_REQUIRED = "AI_MIGRATION_REPORT_REQUIRED";
    public static final String AI_MIGRATION_REPORT_STALE = "AI_MIGRATION_REPORT_STALE";
    /** 迁移执行遇到重试必然复现的失败（工作区被篡改、执行器配置无效、补丁生成失败等）。 */
    public static final String AI_MIGRATION_NOT_RETRYABLE = "AI_MIGRATION_NOT_RETRYABLE";
    /** 构建验证：DONE 合同行但 verify_result.json 缺失/坏 JSON/与合同矛盾（重跑结果相同，不可重试）。 */
    public static final String AI_MIGRATION_VERIFY_OUTPUT_INVALID = "AI_MIGRATION_VERIFY_OUTPUT_INVALID";
    /** 构建验证：执行器容器超时（不可重试）。 */
    public static final String AI_MIGRATION_VERIFY_TIMED_OUT = "AI_MIGRATION_VERIFY_TIMED_OUT";
    /** 构建验证：被验证的迁移运行未处于 SUCCEEDED（不可重试）。 */
    public static final String AI_MIGRATION_VERIFY_RUN_NOT_SUCCEEDED = "AI_MIGRATION_VERIFY_RUN_NOT_SUCCEEDED";
    /** 构建验证：迁移运行无可用 git 工作区（不可重试）。 */
    public static final String AI_MIGRATION_VERIFY_WORKSPACE_UNAVAILABLE = "AI_MIGRATION_VERIFY_WORKSPACE_UNAVAILABLE";
    /** 构建验证：零改动迁移（无 ai-finish 产物提交或全 NO_WORK_NEEDED 条目）发起即拒（重跑结果相同，不可重试）。 */
    public static final String AI_MIGRATION_VERIFY_NOTHING_TO_VERIFY = "AI_MIGRATION_VERIFY_NOTHING_TO_VERIFY";
    /** 发布修复（API 409，非任务错误）：verify run 无 verifiedHead 基线或区间无修复提交。 */
    public static final String AI_MIGRATION_VERIFY_NO_FIX_TO_PUBLISH = "AI_MIGRATION_VERIFY_NO_FIX_TO_PUBLISH";
    /** 性能优化：关联的构建验证未处于 SUCCEEDED（前置未收口，不可重试）。 */
    public static final String AI_MIGRATION_OPTIMIZE_VERIFY_NOT_SUCCEEDED = "AI_MIGRATION_OPTIMIZE_VERIFY_NOT_SUCCEEDED";
    /** 性能优化：DONE 合同行但 optimize_result.json 缺失/坏 JSON/与合同矛盾（重跑结果相同，不可重试）。 */
    public static final String AI_MIGRATION_OPTIMIZE_OUTPUT_MISSING = "AI_MIGRATION_OPTIMIZE_OUTPUT_MISSING";

    private TaskErrorCode() {
    }
}
