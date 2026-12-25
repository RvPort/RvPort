package cn.rvport.backend.source.runtime;

import cn.rvport.backend.config.RvPortProperties;
import cn.rvport.backend.credential.CredentialService;
import cn.rvport.backend.project.ProjectRepository;
import cn.rvport.backend.project.ProjectSourceInputType;
import cn.rvport.backend.project.ProjectStage;
import cn.rvport.backend.project.ProjectView;
import cn.rvport.backend.optimization.OptimizationCycleService;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.source.SourceRevisionView;
import cn.rvport.backend.task.TaskErrorCode;
import cn.rvport.backend.task.TaskEventResource;
import cn.rvport.backend.task.TaskEventService;
import cn.rvport.backend.task.TaskExecutionException;
import cn.rvport.backend.task.TaskLogType;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.task.ToolRunRepository;
import cn.rvport.backend.worker.TaskExecutionContext;
import cn.rvport.backend.worker.TaskAttemptLostException;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class SourceFetchRuntimeService {

    private static final String TOOL_NAME = "rvport-git-sync";
    private static final String TOOL_VERSION = "1";
    @org.springframework.beans.factory.annotation.Value("${rvport.source.submodules.total-timeout-seconds:" + GitSyncCommand.DEFAULT_TIMEOUT_SECONDS + "}")
    private int totalTimeoutSeconds = GitSyncCommand.DEFAULT_TIMEOUT_SECONDS;

    private final SourceRepository sourceRepository;
    private final ProjectRepository projectRepository;
    private final CredentialService credentialService;
    private final GitClientAdapter gitClientAdapter;
    private final ToolRunRepository toolRunRepository;
    private final RvPortProperties properties;
    private final OptimizationCycleService optimizationCycleService;
    private final TaskEventService taskEventService;
    private final cn.rvport.backend.source.baseline.SourceImportService imports;
    private final cn.rvport.backend.source.submodule.GitOriginRepository origins;
    private final cn.rvport.backend.source.submodule.GitSubmoduleResolver submodules;

    public SourceFetchRuntimeService(
            SourceRepository sourceRepository,
            ProjectRepository projectRepository,
            CredentialService credentialService,
            GitClientAdapter gitClientAdapter,
            ToolRunRepository toolRunRepository,
            RvPortProperties properties,
            OptimizationCycleService optimizationCycleService,
            TaskEventService taskEventService,
            cn.rvport.backend.source.baseline.SourceImportService imports,
            cn.rvport.backend.source.submodule.GitOriginRepository origins,
            cn.rvport.backend.source.submodule.GitSubmoduleResolver submodules
    ) {
        this.sourceRepository = sourceRepository;
        this.projectRepository = projectRepository;
        this.credentialService = credentialService;
        this.gitClientAdapter = gitClientAdapter;
        this.toolRunRepository = toolRunRepository;
        this.properties = properties;
        this.optimizationCycleService = optimizationCycleService;
        this.taskEventService = taskEventService;
        this.imports=imports;
        this.origins=origins;this.submodules=submodules;
    }

    public SourceRevisionView sync(SourceGitSyncInput input, TaskExecutionContext context) {
        validate(input, context);
        context.throwIfCancellationRequested();
        var replay=imports.replay(input.projectId(),context.task().createdBy(),input.sourceImportId(),context);
        if(replay!=null)return replay;
        var expected=new cn.rvport.backend.source.baseline.SourceImportService.Expected(input.expectedHeadCommit(),input.expectedWorkspaceVersion());
        if(!expected.equals(imports.preflight(input.projectId(),input.activate())))
            throw cn.rvport.backend.source.baseline.SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
        UUID toolRunId = createToolRun(context);
        UUID revisionId = UUID.randomUUID();
        Path projectRoot = sourceRoot().resolve(input.projectId().toString()).normalize();
        Path tempDir = projectRoot.resolve(".tmp-" + revisionId).normalize();
        Path finalDir = projectRoot.resolve(revisionId.toString()).normalize();
        CredentialService.GitRuntimeCredential credential = null;
        cn.rvport.backend.source.submodule.GitImportBudget budget = null;
        try {
            context.progress(10, "开始 Git 源码同步");
            context.publish(() -> { requireGitSourceInput(input); return null; });
            context.throwIfCancellationRequested();
            deleteRecursively(tempDir);
            Files.createDirectories(projectRoot);
            credential = input.credentialId() == null ? null : credentialService.gitRuntimeCredential(input.credentialId(), input.projectId());
            String url;
            try { url=cn.rvport.backend.source.submodule.SubmoduleUrl.normalize(input.gitUrl()); }
            catch(IllegalArgumentException invalid) {throw new cn.rvport.backend.source.submodule.SubmoduleFailure("SOURCE_SUBMODULE_INPUT_REJECTED","MAIN_FETCH","",null,"UNSAFE_INPUT",false);}
            String pinned = origins.pinned(input.projectId(), context.task().id(), input.sourceImportId(), url);
            java.time.Instant deadline = deadline(context.task(),java.time.Instant.now(),totalTimeoutSeconds);
            budget = submodules.budget(tempDir, deadline, context);
            var activeBudget = budget;
            GitSyncCommand command = new GitSyncCommand(
                    input.gitUrl(),
                    pinned == null ? blankToNull(input.gitBranch()) : null,
                    pinned == null ? blankToNull(input.gitCommit()) : pinned,
                    tempDir,
                    credential,
                    Duration.ofSeconds(Math.max(1,totalTimeoutSeconds)),
                    process -> activeBudget.register(process), true
            );
            GitSyncResult result;
            try {result=gitClientAdapter.sync(command);}
            catch(GitRuntimeException failed) {
                budget.check();
                throw new cn.rvport.backend.source.submodule.SubmoduleFailure("SOURCE_SUBMODULE_FETCH_FAILED","MAIN_FETCH","",pinned,"PROCESS_FAILED",false);
            }
            budget.check();
            context.throwIfCancellationRequested();
            writeLogs(context, result);
            if (result.exitCode() != 0) {
                throw cn.rvport.backend.source.submodule.GitSubmoduleResolver.fetchFailure(result,"MAIN_FETCH","",pinned);
            }
            context.publish(() -> origins.pin(input.projectId(), context.task().id(), input.sourceImportId(), url, result.actualCommit()));
            var originCommand = new GitSyncCommand(command.gitUrl(), blankToNull(input.gitBranch()), blankToNull(input.gitCommit()),
                    tempDir, command.credential(), command.timeout(), command.processRegistrar(), true);
            var expanded = submodules.resolve(originCommand, result.actualCommit(), input.sourceImportId(),
                    imports.usesExpandedOrigin(input.projectId()), deadline, context);
            budget.check();
            moveWorktree(tempDir, finalDir);
            context.throwIfCancellationRequested();
            var origin=new SourceRevisionView(revisionId,input.projectId(),cn.rvport.backend.source.SourceRevisionType.GIT,input.versionLabel(),input.gitUrl(),
                    input.gitUrl(),input.gitBranch(),expanded.commit(),null,finalDir.toString(),input.versionNote(),false,context.task().createdBy(),OffsetDateTime.now(),expanded.origin());
            SourceRevisionView revision=imports.publish(origin,input.sourceImportId(),
                    new cn.rvport.backend.source.baseline.SourceImportService.Expected(input.expectedHeadCommit(),input.expectedWorkspaceVersion()),context);
            context.publish(()->{toolRunRepository.finish(toolRunId,TaskStatus.SUCCEEDED,result.exitCode(),successSummary(input,revision,result));return null;});
            context.progress(90, "Git 源码同步完成");
            return revision;
        } catch (TaskAttemptLostException ex) {
            deleteRecursively(tempDir);
            // 已发布目录在 managed/revisions 下，由发布操作负责恢复。
            throw ex;
        } catch (cn.rvport.backend.worker.TaskCancelledException ex) {
            // 取消由 Worker 结束任务并清除中断标志；不能在中断线程上写数据库或降级为普通获取失败。
            throw ex;
        } catch (TaskExecutionException ex) {
            deleteRecursively(tempDir);
            if (ex instanceof cn.rvport.backend.source.submodule.SubmoduleFailure failure) {
                context.publish(() -> { sourceRepository.failImport(input.sourceImportId(), failure.safeMessage());
                    toolRunRepository.finish(toolRunId, TaskStatus.FAILED, (Integer)failure.details().get("exitCode"), failure.details()); return null; });
                context.log(TaskLogType.STDERR, cn.rvport.backend.source.submodule.GitDiagnosticJson.encode(failure.details()));
            }
            throw ex;
        } catch (cn.rvport.backend.common.error.ApiException ex) {
            deleteRecursively(tempDir);
            var details=new LinkedHashMap<String,Object>(ex.details());details.putIfAbsent("reasonCode",ex.code());
            details.put("phase","SOURCE_OBJECT_UNSUPPORTED".equals(ex.code())?"FLATTEN":"PUBLISH");details.put("retryable",false);
            context.publish(()->{sourceRepository.failImport(input.sourceImportId(),ex.getMessage());
                toolRunRepository.finish(toolRunId,TaskStatus.FAILED,null,details);return null;});
            throw ex;
        } catch (Exception ex) {
            deleteRecursively(tempDir);
            context.publish(() -> {
                sourceRepository.failImport(input.sourceImportId(), "Git 同步失败");
                toolRunRepository.finish(toolRunId, TaskStatus.FAILED, null, Map.of("error", "Git 同步失败"));
                return null;
            });
            throw new TaskExecutionException(TaskErrorCode.HANDLER_FAILED, "Git 同步失败", ex);
        } finally {
            if(budget!=null)budget.close();
            // 发布得到的是 managed/revisions 下的新快照，获取副本永不作为正式源码目录。
            deleteRecursively(tempDir);
            deleteRecursively(finalDir);
        }
    }

    private void validate(SourceGitSyncInput input, TaskExecutionContext context) {
        if (input == null || input.projectId() == null || input.sourceImportId() == null || input.gitUrl() == null || input.gitUrl().isBlank()) {
            throw new TaskExecutionException(TaskErrorCode.INPUT_INVALID, "Git 同步任务输入非法", null);
        }
        if (!input.projectId().equals(context.task().projectId())) {
            throw new TaskExecutionException(TaskErrorCode.INPUT_INVALID, "Git 同步任务项目不匹配", null);
        }
    }

    private void requireGitSourceInput(SourceGitSyncInput input) {
        ProjectView project = projectRepository.findById(input.projectId())
                .orElseThrow(() -> new TaskExecutionException(TaskErrorCode.INPUT_INVALID, "项目不存在", null));
        if (project.sourceInputType() == ProjectSourceInputType.ARCHIVE) {
            sourceRepository.failImport(input.sourceImportId(), "项目源码来源已锁定为 ARCHIVE");
            throw new TaskExecutionException(TaskErrorCode.INPUT_INVALID, "项目源码来源已锁定为 ARCHIVE", null);
        }
    }

    private UUID createToolRun(TaskExecutionContext context) {
        return context.publish(() -> toolRunRepository.create(
                context.task().projectId(),
                context.task().id(),
                TOOL_NAME,
                TOOL_VERSION,
                "Git 源码同步",
                TaskStatus.RUNNING,
                OffsetDateTime.now()
        ));
    }

    private void writeLogs(TaskExecutionContext context, GitSyncResult result) {
        if (result.stdout() != null && !result.stdout().isBlank()) {
            context.log(TaskLogType.STDOUT, result.stdout());
        }
        if (result.stderr() != null && !result.stderr().isBlank()) {
            context.log(TaskLogType.STDERR, result.stderr());
        }
    }

    private Map<String, Object> successSummary(SourceGitSyncInput input, SourceRevisionView revision, GitSyncResult result) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("gitUrl", input.gitUrl());
        summary.put("gitBranch", blankToNull(input.gitBranch()));
        summary.put("gitCommit", revision.gitCommit());
        summary.put("sourceRevisionId", revision.id());
        summary.put("activated", revision.active());
        summary.put("durationMs", result.duration().toMillis());
        return summary;
    }

    private void moveWorktree(Path tempDir, Path finalDir) throws IOException {
        Files.createDirectories(finalDir.getParent());
        try {
            Files.move(tempDir, finalDir, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tempDir, finalDir);
        }
    }

    private Path sourceRoot() {
        String value = properties.runtime() == null ? null : properties.runtime().sourceDir();
        return Path.of(value == null || value.isBlank() ? "./runtime/sources" : value)
                .toAbsolutePath()
                .normalize();
    }

    private void deleteRecursively(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (var stream = Files.walk(path)) {
            stream.sorted(Comparator.reverseOrder()).forEach(item -> {
                try {
                    Files.deleteIfExists(item);
                } catch (IOException ignored) {
                    // 清理失败不覆盖主要执行结果，后续同名临时目录会再次尝试清理。
                }
            });
        } catch (IOException ignored) {
            // 同上。
        }
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    static java.time.Instant deadline(cn.rvport.backend.task.TaskView task,java.time.Instant now,int seconds) {
        var limit=now.plusSeconds(Math.max(1,seconds));
        if(task.startedAt()!=null && task.timeoutSeconds()!=null && task.timeoutSeconds()>0) {
            var taskLimit=task.startedAt().toInstant().plusSeconds(task.timeoutSeconds());
            if(taskLimit.isBefore(limit))return taskLimit;
        }
        return limit;
    }
}
