package cn.rvport.backend.worker;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.jooq.tables.records.TasksRecord;
import cn.rvport.backend.mail.MailConfigService;
import cn.rvport.backend.mail.MailDeliveryService;
import cn.rvport.backend.task.TaskErrorCode;
import cn.rvport.backend.task.TaskEventService;
import cn.rvport.backend.task.TaskEventType;
import cn.rvport.backend.task.TaskExecutionException;
import cn.rvport.backend.task.TaskLogService;
import cn.rvport.backend.task.TaskLogEventService;
import cn.rvport.backend.task.TaskLogSseBroker;
import cn.rvport.backend.task.TaskRepository;
import cn.rvport.backend.task.TaskRuntimeHandleRepository;
import cn.rvport.backend.task.TaskRuntimeHandleStatus;
import cn.rvport.backend.task.TaskRuntimeHandleView;
import cn.rvport.backend.task.TaskSecretPayloadService;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.task.TaskView;
import cn.rvport.backend.user.UserRepository;
import cn.rvport.backend.user.UserView;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class TaskWorkerService {

    private static final Logger log = LoggerFactory.getLogger(TaskWorkerService.class);

    private final TaskRepository taskRepository;
    private final TaskEventService taskEventService;
    private final TaskHandlerRegistry taskHandlerRegistry;
    private final TaskLogService taskLogService;
    private final TaskLogEventService taskLogEventService;
    private final TaskLogSseBroker taskLogSseBroker;
    private final ObjectMapper objectMapper;
    private final MailDeliveryService mailDeliveryService;
    private final MailConfigService mailConfigService;
    private final UserRepository userRepository;
    private final TaskRuntimeHandleRepository runtimeHandleRepository;
    private final TaskSecretPayloadService taskSecretPayloadService;
    private final TaskExecutionRegistry taskExecutionRegistry;
    private final WorkerInstanceIdProvider workerInstanceIdProvider;
    private final TaskRetryPolicy taskRetryPolicy = new TaskRetryPolicy();
    private final TaskAttemptService attempts;
    private final cn.rvport.backend.source.baseline.SourceTaskGate sourceGate;
    private final TaskDomainFinalizationService domainFinalization;

    public TaskWorkerService(
            TaskRepository taskRepository,
            TaskEventService taskEventService,
            TaskHandlerRegistry taskHandlerRegistry,
            TaskLogService taskLogService,
            TaskLogEventService taskLogEventService,
            TaskLogSseBroker taskLogSseBroker,
            ObjectMapper objectMapper,
            MailDeliveryService mailDeliveryService,
            MailConfigService mailConfigService,
            UserRepository userRepository,
            TaskRuntimeHandleRepository runtimeHandleRepository,
            TaskSecretPayloadService taskSecretPayloadService,
            TaskExecutionRegistry taskExecutionRegistry,
            WorkerInstanceIdProvider workerInstanceIdProvider,
            TaskAttemptService attempts,
            cn.rvport.backend.source.baseline.SourceTaskGate sourceGate,
            TaskDomainFinalizationService domainFinalization
    ) {
        this.taskRepository = taskRepository;
        this.taskEventService = taskEventService;
        this.taskHandlerRegistry = taskHandlerRegistry;
        this.taskLogService = taskLogService;
        this.taskLogEventService = taskLogEventService;
        this.taskLogSseBroker = taskLogSseBroker;
        this.objectMapper = objectMapper;
        this.mailDeliveryService = mailDeliveryService;
        this.mailConfigService = mailConfigService;
        this.userRepository = userRepository;
        this.runtimeHandleRepository = runtimeHandleRepository;
        this.taskSecretPayloadService = taskSecretPayloadService;
        this.taskExecutionRegistry = taskExecutionRegistry;
        this.workerInstanceIdProvider = workerInstanceIdProvider;
        this.attempts = attempts;
        this.sourceGate=sourceGate;
        this.domainFinalization=domainFinalization;
    }

    public void process(UUID taskId) {
        process(taskId, 1, 1);
    }

    public void process(UUID taskId, int attempt, int maxAttempts) {
        TasksRecord existing = taskRepository.findRecordById(taskId).orElse(null);
        if (existing == null) {
            log.warn("Task message skipped because task does not exist taskId={}", taskId);
            return;
        }

        TaskAttemptService.Claim claim = attempts.claim(taskId, workerInstanceIdProvider.workerInstanceId());
        if (claim == null) {
            log.info("Task message skipped because task is not claimable taskId={} status={}", taskId, existing.getStatus());
            return;
        }
        TaskView claimed = claim.task();
        // KB 诊断及重试预算以数据库实际领取次数为准，重投消息的计数不覆盖执行身份。
        int effectiveAttempt = cn.rvport.backend.task.RvPortTaskTypes.KB_SCAN.equals(claimed.type())
                ? claimed.retryCount() + 1 : Math.max(attempt, claimed.retryCount() + 1);
        TaskRuntimeHandleView runtimeHandle = claim.handle();

        Boolean started = current(claim, () -> {
        taskEventService.append(
                claimed.projectId(),
                claimed.id(),
                TaskEventType.STARTED,
                TaskStatus.RUNNING,
                claimed.progress(),
                claimed.message()
        );
        return true;
        });
        if (!Boolean.TRUE.equals(started)) {
            return;
        }

        TaskHandler handler = taskHandlerRegistry.find(claimed.type()).orElse(null);
        if (handler == null) {
            current(claim, () -> {
                fail(claimed, TaskErrorCode.HANDLER_NOT_FOUND, "任务类型没有可用处理器");
                runtimeHandleRepository.markError(runtimeHandle.id(), TaskRuntimeHandleStatus.FAILED,
                        TaskErrorCode.HANDLER_NOT_FOUND, "任务类型没有可用处理器");
                return null;
            });
            return;
        }

        RunningTaskHandle runningTaskHandle = new RunningTaskHandle(
                claimed.id(),
                runtimeHandle.id(),
                Thread.currentThread(),
                runtimeHandleRepository
        );
        taskExecutionRegistry.register(runningTaskHandle);

        try {
            sourceGate.requireExecution(claimed,existing.getInputSnapshot());
            TaskExecutionContext context = new DefaultTaskExecutionContext(
                    claimed,
                    existing.getInputSnapshot(),
                    taskRepository,
                    taskEventService,
                    taskLogService,
                    taskLogEventService,
                    objectMapper,
                    runningTaskHandle,
                    null
            ).withAttemptService(attempts);
            TaskHandlerResult result = handler.handle(context);
            TaskView completed = current(claim, () -> {
                TaskView value = taskRepository.completeIfActive(
                    claimed.id(),
                    TaskStatus.SUCCEEDED,
                    result.message(),
                    null,
                    null
            );
            if (value != null) {
                taskEventService.append(
                        value.projectId(),
                        value.id(),
                        TaskEventType.SUCCEEDED,
                        TaskStatus.SUCCEEDED,
                        value.progress(),
                        value.message()
                );
                runningTaskHandle.markTerminated(TaskRuntimeHandleStatus.TERMINATED);
            }
            return value;
            });
            if (completed == null) {
                return;
            }
            cleanupTaskSecrets(completed);
            notifyTaskTerminal(completed);
            taskLogSseBroker.publishTerminal(completed);
        } catch (TaskAttemptLostException ex) {
            Thread.interrupted();
            reportControlDecision(claimed,runtimeHandle.id(),"ATTEMPT_LOST");
            if(finishCancelledReport(claimed))runningTaskHandle.markTerminated(TaskRuntimeHandleStatus.CANCELLED);
            log.info("Task attempt stopped after losing ownership taskId={} handleId={}", taskId, runtimeHandle.id());
        } catch (TaskCancelledException ex) {
            reportControlDecision(claimed,runtimeHandle.id(),"CANCELLED");
            // 中断已经被转换为业务取消；数据库收尾和队列 ACK 不能继承中断标志。
            Thread.interrupted();
            TaskView current = taskRepository.findById(claimed.id()).orElse(claimed);
            if (taskRepository.isTerminal(current.status()) && current.status() != TaskStatus.CANCELLED) {
                return;
            }
            if (!taskRepository.isTerminal(current.status())) {
                current = current(claim, () -> {
                    TaskView cancelled = taskRepository.completeIfActive(claimed.id(), TaskStatus.CANCELLED, "任务已取消", null, null);
                    if (cancelled != null) {
                        taskEventService.append(cancelled.projectId(), cancelled.id(), TaskEventType.CANCELLED,
                                TaskStatus.CANCELLED, cancelled.progress(), cancelled.message());
                    }
                    return cancelled;
                });
                if (current == null) {
                    return;
                }
            }
            runningTaskHandle.markTerminated(TaskRuntimeHandleStatus.CANCELLED);
            finishCancelledReport(claimed);
            cleanupTaskSecrets(current);
            taskLogSseBroker.publishTerminal(current);
        } catch (TaskExecutionException ex) {
            if (ex.getCause() == null) {
                log.warn("Task execution failed taskId={} type={} code={} message={}",
                        claimed.id(), claimed.type(), ex.errorCode(), safeMessage(ex.safeMessage()));
            } else {
                log.warn("Task execution failed taskId={} type={} code={} message={} causeClass={} causeMessage={}",
                        claimed.id(), claimed.type(), ex.errorCode(), safeMessage(ex.safeMessage()),
                        ex.getCause().getClass().getName(), safeMessage(ex.getCause().getMessage()), sanitizedThrowable(ex));
            }
            retryOrFail(claim, effectiveAttempt, maxAttempts, ex.errorCode(), ex.safeMessage(), ex);
        } catch (ApiException ex) {
            String errorCode = taskErrorCode(ex.code());
            log.warn("Task handler rejected request taskId={} type={} code={} message={}",
                    claimed.id(), claimed.type(), errorCode, ex.getMessage());
            retryOrFail(claim, effectiveAttempt, maxAttempts, errorCode, ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            log.warn("Task handler failed taskId={} type={}", claimed.id(), claimed.type(), ex);
            retryOrFail(claim, effectiveAttempt, maxAttempts, TaskErrorCode.HANDLER_FAILED, safeMessage(ex), ex);
        } finally {
            Thread.interrupted();
            taskExecutionRegistry.remove(runningTaskHandle);
        }
    }

    private void retryOrFail(
            TaskAttemptService.Claim claim,
            int attempt,
            int maxAttempts,
            String errorCode,
            String errorMessage,
            RuntimeException cause
    ) {
        Thread.interrupted();
        TaskView task = claim.task();
        Boolean retry = current(claim, () -> {
        boolean allowed=taskRetryPolicy.shouldRetry(errorCode,cause) && attempt < maxAttempts;
        if (allowed) {
            TaskView queued = taskRepository.markRetry(
                    task.id(),
                    attempt,
                    "任务执行失败，等待第 " + (attempt + 1) + " 次重试",
                    errorCode,
                    errorMessage
            );
            if (queued == null) {
                kbRetryDecision(claim, cause, attempt, maxAttempts, false);
                reportRetryDecision(claim,cause,attempt,maxAttempts,false);
                log.warn("Task retry skipped because task no longer exists taskId={}", task.id());
                return false;
            }
            kbRetryDecision(claim, cause, attempt, maxAttempts, true);
            taskEventService.append(
                    queued.projectId(),
                    queued.id(),
                    TaskEventType.QUEUED,
                    TaskStatus.QUEUED,
                    queued.progress(),
                    queued.message()
            );
            runtimeHandleRepository.markError(claim.handle().id(), TaskRuntimeHandleStatus.FAILED, errorCode, errorMessage);
            reportRetryDecision(claim,cause,attempt,maxAttempts,true);
            return true;
        }
        kbRetryDecision(claim, cause, attempt, maxAttempts, false);
        fail(task, errorCode, errorMessage);
        runtimeHandleRepository.markError(claim.handle().id(), TaskRuntimeHandleStatus.FAILED, errorCode, errorMessage);
        reportRetryDecision(claim,cause,attempt,maxAttempts,false);
        return false;
        });
        if (Boolean.TRUE.equals(retry)) {
            throw new TaskRetryableException(errorMessage, cause);
        }
    }

    private void reportRetryDecision(TaskAttemptService.Claim claim,RuntimeException cause,int attempt,int maxAttempts,boolean scheduled) {
        var failure=TaskRetryPolicy.reportFailure(cause);
        if(failure==null)return;
        var details=failure.diagnostics();var event=new java.util.LinkedHashMap<String,Object>();
        event.put("diagnosticId",details.get("diagnosticId"));event.put("taskId",claim.task().id());event.put("attemptId",claim.handle().id());
        event.put("retryable",failure.retryable());event.put("retryScheduled",scheduled);
        event.put("attempt",attempt);event.put("maxAttempts",maxAttempts);event.put("remainingBudgetSeconds",details.get("remainingBudgetSeconds"));
        event.put("decisionReason",scheduled?"RETRY_ALLOWED":"INCOMPLETE".equals(details.get("cleanup"))?"CLEANUP_INCOMPLETE":
                !failure.retryable()?"NON_RETRYABLE":!failure.budgetAvailable()?"BUDGET_EXHAUSTED":attempt>=maxAttempts?"ATTEMPTS_EXHAUSTED":"TASK_NOT_ACTIVE");
        try {
            String text="REPORT_AI_RETRY_DECISION "+objectMapper.writeValueAsString(event)+"\n";
            taskLogService.append(claim.task().projectId(),claim.task().id(),cn.rvport.backend.task.TaskLogType.STDERR,text);
            taskLogEventService.append(claim.task().projectId(),claim.task().id(),cn.rvport.backend.task.TaskLogType.STDERR,text);
        } catch(TaskAttemptLostException lost) {throw lost;}
        catch(Exception unavailable) {log.warn("Report AI retry diagnostic unavailable taskId={} attemptId={} diagnosticId={}",
                claim.task().id(),claim.handle().id(),details.get("diagnosticId"));}
    }

    private void kbRetryDecision(TaskAttemptService.Claim claim, RuntimeException cause, int attempt, int maximum, boolean scheduled) {
        if (!(cause instanceof cn.rvport.backend.kb.runtime.KbScanFailure failure)) return;
        var details = failure.diagnostics();
        details.put("attemptNumber", attempt);
        details.put("maxAttempts", maximum);
        details.put("retryScheduled", scheduled);
        details.put("retryDecisionReason", scheduled ? "RETRY_ALLOWED" : !failure.retryable() ? "NON_RETRYABLE" : attempt >= maximum ? "ATTEMPTS_EXHAUSTED" : "TASK_NOT_ACTIVE");
        try {
            var json = objectMapper.writeValueAsString(details);
            var notification = new java.util.LinkedHashMap<String,Object>();
            notification.put("taskId", claim.task().id()); notification.put("attemptId", claim.handle().id());
            notification.put("diagnosticId", details.get("diagnosticId")); notification.put("reasonCode", failure.errorCode());
            notification.put("retryScheduled", scheduled);
            var notice = objectMapper.writeValueAsString(notification);
            attempts.isolatedDiagnostic(() -> {
            taskRepository.kbRetryDecision(claim.task().id(), claim.handle().id(), org.jooq.JSONB.valueOf(json));
            taskEventService.append(claim.task().projectId(), claim.task().id(), TaskEventType.LOG,
                    scheduled ? TaskStatus.QUEUED : TaskStatus.FAILED, claim.task().progress(),
                    "KB 扫描诊断已更新 / KB scan diagnostics updated", "WARN", notice);
            taskLogService.append(claim.task().projectId(), claim.task().id(), cn.rvport.backend.task.TaskLogType.STDERR, "KB_SCAN_RETRY_DECISION " + json + "\n");
            taskLogEventService.append(claim.task().projectId(), claim.task().id(), cn.rvport.backend.task.TaskLogType.STDERR, "KB_SCAN_RETRY_DECISION " + json + "\n");
            });
        } catch (TaskAttemptLostException lost) { throw lost; }
        catch (Exception unavailable) {
            log.warn("KB_RETRY_DIAGNOSTIC_UNAVAILABLE taskId={} attemptId={} reasonCode={}", claim.task().id(), claim.handle().id(), failure.errorCode());
        }
    }

    private void reportControlDecision(TaskView task,UUID attemptId,String reason) {
        if(!cn.rvport.backend.task.RvPortTaskTypes.REPORT_GENERATE.equals(task.type()))return;
        // 取消或围栏失效后只记录安全运维事实，不追加任务领域数据。
        log.info("REPORT_AI_RETRY_DECISION {\"taskId\":\"{}\",\"attemptId\":\"{}\",\"diagnosticId\":null,\"retryable\":false,\"retryScheduled\":false,\"decisionReason\":\"{}\",\"remainingBudgetSeconds\":null}",
                task.id(),attemptId,reason);
    }

    private boolean finishCancelledReport(TaskView task) {
        if(!cn.rvport.backend.task.RvPortTaskTypes.REPORT_GENERATE.equals(task.type()))return false;
        var latest=taskRepository.findById(task.id()).orElse(null);
        if(latest==null || latest.status()!=TaskStatus.CANCELLED)return false;
        // reconcile 重新锁定已取消的任务，独立于旧 attempt；不允许迟到结果发布或改变成功任务。
        try {domainFinalization.reconcile(task.id());return true;}
        catch(RuntimeException unavailable) {
            log.warn("Cancelled report finalization deferred to reconciliation taskId={}",task.id());
            return false;
        }
    }

    private <T> T current(TaskAttemptService.Claim claim, java.util.function.Supplier<T> operation) {
        try {
            return attempts.publish(claim.task().id(), claim.handle().id(), operation);
        } catch (TaskAttemptLostException ex) {
            log.info("Late task write ignored taskId={} handleId={}", claim.task().id(), claim.handle().id());
            return null;
        }
    }

    private String taskErrorCode(String apiErrorCode) {
        if ("CREDENTIAL_NOT_FOUND".equals(apiErrorCode)) {
            return TaskErrorCode.CREDENTIAL_NOT_FOUND;
        }
        if ("CREDENTIAL_DECRYPT_FAILED".equals(apiErrorCode)) {
            return TaskErrorCode.CREDENTIAL_DECRYPT_FAILED;
        }
        if (apiErrorCode != null && apiErrorCode.startsWith("CREDENTIAL_")) {
            return TaskErrorCode.CREDENTIAL_INVALID;
        }
        return apiErrorCode == null || apiErrorCode.isBlank() ? TaskErrorCode.HANDLER_FAILED : apiErrorCode;
    }

    private void fail(TaskView task, String errorCode, String errorMessage) {
        TaskView failed = taskRepository.completeIfActive(
                task.id(),
                TaskStatus.FAILED,
                errorMessage,
                errorCode,
                errorMessage
        );
        if (failed == null) {
            log.warn("Task failure skipped because task no longer exists taskId={}", task.id());
            return;
        }
        taskEventService.append(
                failed.projectId(),
                failed.id(),
                TaskEventType.FAILED,
                TaskStatus.FAILED,
                failed.progress(),
                failed.message()
        );
        cleanupTaskSecrets(failed);
        Runnable notification = () -> {
            notifyTaskTerminal(failed);
            taskLogSseBroker.publishTerminal(failed);
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            notification.run();
                        }
                    });
        } else {
            notification.run();
        }
    }

    private void cleanupTaskSecrets(TaskView task) {
        try {
            int deleted = taskSecretPayloadService.deleteByTaskId(task.id());
            if (deleted > 0) {
                log.debug("Task temporary secret payloads deleted taskId={} count={}", task.id(), deleted);
            }
        } catch (RuntimeException ex) {
            log.warn("Task temporary secret cleanup failed taskId={}", task.id(), ex);
        }
    }

    private void notifyTaskTerminal(TaskView task) {
        try {
            if (!mailConfigService.currentConfig().enabled()) {
                return;
            }
            UserView user = userRepository.findById(task.createdBy()).orElse(null);
            if (user == null || user.email() == null || user.email().isBlank()) {
                return;
            }
            String subject = "RvPort 任务已完成：" + task.status();
            String body = """
                    你的 RvPort 任务已进入终态。

                    任务 ID: %s
                    任务类型: %s
                    任务状态: %s
                    摘要: %s

                    请登录 RvPort 查看详情。
                    """.formatted(task.id(), task.type(), task.status(), safeMailLine(task.message()));
            mailDeliveryService.sendTaskCompleted(user.email(), subject, body);
        } catch (RuntimeException ex) {
            log.warn("Task terminal mail notification failed taskId={}", task.id(), ex);
        }
    }

    private String safeMailLine(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return value.replaceAll("(?i)(password|token|privateKey|private_key|passphrase|secret)\\S*", "$1=******");
    }

    private String safeMessage(RuntimeException ex) {
        String message = ex.getMessage();
        return safeMessage(message);
    }

    private String safeMessage(String message) {
        if (message == null || message.isBlank()) {
            return "任务执行失败";
        }
        String sanitized = message
                .replace('\\', '/')
                .replaceAll("(?i)(password|private[_-]?key|passphrase|secret|token)(\\s*[=:]\\s*)\\S+", "$1$2[REDACTED]")
                .replaceAll("(?i)authorization:\\s*bearer\\s+\\S+", "Authorization: Bearer [REDACTED]")
                .replaceAll("(?i)[A-Za-z]:/[^\\s]+", "<server-path-redacted>")
                .replaceAll("(^|\\s)/[^\\s]+", "$1<server-path-redacted>");
        return sanitized.length() > 500 ? sanitized.substring(0, 500) : sanitized;
    }

    private RuntimeException sanitizedThrowable(TaskExecutionException ex) {
        RuntimeException sanitized = new RuntimeException(safeMessage(ex.getMessage()), sanitizedCause(ex.getCause()));
        sanitized.setStackTrace(ex.getStackTrace());
        return sanitized;
    }

    private Throwable sanitizedCause(Throwable cause) {
        if (cause == null) {
            return null;
        }
        RuntimeException sanitized = new RuntimeException(safeMessage(cause.getMessage()));
        sanitized.setStackTrace(cause.getStackTrace());
        return sanitized;
    }
}
