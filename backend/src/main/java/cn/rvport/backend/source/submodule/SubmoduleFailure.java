package cn.rvport.backend.source.submodule;

import cn.rvport.backend.task.TaskExecutionException;
import java.util.LinkedHashMap;
import java.util.Map;

/** 仅包含允许落盘的诊断值，不附带原始进程异常。 */
public final class SubmoduleFailure extends TaskExecutionException {
    private final Map<String, Object> details;
    private final boolean retryable;
    public SubmoduleFailure(String code, String phase, String path, String commit, String reason, boolean retryable) {
        this(code,phase,path,commit,reason,retryable,Map.of());
    }
    private SubmoduleFailure(String code, String phase, String path, String commit, String reason, boolean retryable, Map<String,Object> extra) {
        super(code, "Git 子模块导入失败（" + phase + "）：" + (path.isEmpty() ? "主仓库" : path), null);
        this.retryable = retryable;
        var data = new LinkedHashMap<String, Object>();
        data.put("phase", phase); data.put("relativePath", path); data.put("lockedCommit", commit);
        data.put("reason", reason); data.put("retryable", retryable);
        data.put("outputTruncated", false);
        data.putAll(extra);
        data.put("message", safeMessage()); data.put("messageEn", "Git submodule import failed (" + phase + "): " + (path.isEmpty() ? "root repository" : path));
        this.details = java.util.Collections.unmodifiableMap(data);
    }
    public boolean retryable() { return retryable; }
    public Map<String, Object> details() { return details; }
    public SubmoduleFailure limit(long observed, long maximum) {
        return enrich(Map.of("observed",observed,"limit",maximum,"limitName",details.get("reason")));
    }
    public SubmoduleFailure process(int exitCode, boolean truncated) {
        return enrich(Map.of("exitCode",exitCode,"outputTruncated",truncated,
                "errorSummary",details.get("reason"))); // 白名单分类摘要，不保存不受信任的远端正文。
    }
    private SubmoduleFailure enrich(Map<String,Object> extra) {
        return new SubmoduleFailure(errorCode(),details.get("phase").toString(),details.get("relativePath").toString(),
                (String)details.get("lockedCommit"),details.get("reason").toString(),retryable,extra);
    }
}
