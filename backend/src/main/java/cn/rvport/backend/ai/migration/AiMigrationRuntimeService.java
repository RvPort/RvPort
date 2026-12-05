package cn.rvport.backend.ai.migration;

import cn.rvport.backend.archive.ArchiveCandidateRegistrar;
import cn.rvport.backend.artifact.StoredArtifactOwnerType;
import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.artifact.StoredArtifactView;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.kb.FindingView;
import cn.rvport.backend.kb.KbScanRepository;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.source.SourceRevisionView;
import cn.rvport.backend.task.TaskErrorCode;
import cn.rvport.backend.task.TaskExecutionException;
import cn.rvport.backend.worker.TaskExecutionContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** AI_MIGRATION 执行编排：投影 → agent 执行 → 校验 → 产物入库 → 计数回写。 */
@Service
public class AiMigrationRuntimeService {

    static final String ARTIFACT_TYPE_DIFF = "MIGRATION_DIFF";
    static final String ARTIFACT_TYPE_RESULT = "MIGRATION_RESULT";
    /** git 模式派生产物：完整源码快照（tar.gz）与 format-patch 序列（git am 可重放）。 */
    static final String ARTIFACT_TYPE_SOURCE = "MIGRATION_SOURCE";
    static final String ARTIFACT_TYPE_PATCH_SERIES = "MIGRATION_PATCH_SERIES";

    private final AiMigrationRepository repository;
    private final KbScanRepository kbScanRepository;
    private final SourceRepository sourceRepository;
    private final AiMigrationReportSource reportSource;
    private final MigrationStatusWriter statusWriter;
    private final AiMigrationAgentRuntime agentRuntime;
    private final StoredArtifactService storedArtifactService;
    private final ArchiveCandidateRegistrar archiveCandidateRegistrar;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;
    private final cn.rvport.backend.report.review.ReportSourceMaterializer fixedSources;
    private final cn.rvport.backend.source.baseline.SourceAiPublicationService sourcePublication;

    public AiMigrationRuntimeService(AiMigrationRepository repository, KbScanRepository kbScanRepository,
            SourceRepository sourceRepository, AiMigrationReportSource reportSource,
            MigrationStatusWriter statusWriter, AiMigrationAgentRuntime agentRuntime,
            StoredArtifactService storedArtifactService, ArchiveCandidateRegistrar archiveCandidateRegistrar,
            com.fasterxml.jackson.databind.ObjectMapper mapper,
            cn.rvport.backend.report.review.ReportSourceMaterializer fixedSources) {
        this(repository,kbScanRepository,sourceRepository,reportSource,statusWriter,agentRuntime,storedArtifactService,
                archiveCandidateRegistrar,mapper,fixedSources,null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AiMigrationRuntimeService(AiMigrationRepository repository, KbScanRepository kbScanRepository,
            SourceRepository sourceRepository, AiMigrationReportSource reportSource,
            MigrationStatusWriter statusWriter, AiMigrationAgentRuntime agentRuntime,
            StoredArtifactService storedArtifactService, ArchiveCandidateRegistrar archiveCandidateRegistrar,
            com.fasterxml.jackson.databind.ObjectMapper mapper,
            cn.rvport.backend.report.review.ReportSourceMaterializer fixedSources,
            cn.rvport.backend.source.baseline.SourceAiPublicationService sourcePublication) {
        this.repository = repository;
        this.kbScanRepository = kbScanRepository;
        this.sourceRepository = sourceRepository;
        this.reportSource = reportSource;
        this.statusWriter = statusWriter;
        this.agentRuntime = agentRuntime;
        this.storedArtifactService = storedArtifactService;
        this.archiveCandidateRegistrar = archiveCandidateRegistrar;
        this.mapper = mapper;
        this.fixedSources = fixedSources;
        this.sourcePublication = sourcePublication;
    }

    public void migrate(AiMigrationInput input, TaskExecutionContext context) {
        validate(input, context);
        AiMigrationRunView run = repository.findByTaskId(context.task().id())
                .orElseThrow(() -> new TaskExecutionException(TaskErrorCode.RESOURCE_NOT_FOUND, "迁移运行不存在", null));
        if (!Objects.equals(run.taskId(), context.task().id())) {
            throw new TaskExecutionException(TaskErrorCode.PROJECT_MISMATCH, "迁移运行与任务不匹配", null);
        }
        if(!run.id().equals(input.migrationRunId()))
            throw new TaskExecutionException(TaskErrorCode.PROJECT_MISMATCH,"迁移输入与运行不匹配 / Migration run mismatch",null);
        if(sourcePublication!=null) {
            try {
                var resumed=sourcePublication.resume(input,context);
                if(resumed.isPresent()) {
                    context.log(cn.rvport.backend.task.TaskLogType.STDOUT,"AI_MIGRATION_VALIDATED_RESULT_RESUMED");
                    complete(input,run,resumed.get(),context);
                    return;
                }
            } catch(IOException ex) {throw translate(ex);}
        }
        context.publish(() -> {
            repository.markRunning(run.id());
            return null;
        });
        // 输入源（loop change）：报告是唯一权威输入源——执行时复检上下文并从报告条目全量投影。
        cn.rvport.backend.ai.migration.AiMigrationReportSource.ReportItems reportItems =
                input.reportId() == null
                        ? null
                        : reportSource.requireUnchanged(input.projectId(), input.reportId(),
                                input.reportContextHash());
        List<FindingView> findings;
        if (reportItems != null) {
            if(sourcePublication!=null && (!sameVersion(input.executionContext().get("reportReviewRevision"),reportItems.reviewRevision())
                    || !sameVersion(input.executionContext().get("reportMigrationProjectionVersion"),reportItems.migrationProjectionVersion())))
                throw new ApiException(HttpStatus.CONFLICT,"AI_MIGRATION_REPORT_STALE","报告迁移投影已变化 / Report migration projection changed");
            findings = AiMigrationReportItems.adapt(reportItems.items()).findings();
        } else {
            // 兼容路径：旧运行（无报告输入键）按既有 findings 直读；新运行不落此分支
            findings = kbScanRepository.listAllFindingViews(input.scanRunId());
        }
        // 报告路径：一比一投影（人工复核为唯一过滤器）；legacy 无报告路径保持旧规则
        AiMigrationProjector.Projection projection = reportItems != null
                ? AiMigrationProjector.projectReportEntries(input.scanRunId(), findings)
                : AiMigrationProjector.project(input.scanRunId(), findings);
        if (projection.suggestionClass().isEmpty()) {
            throw new TaskExecutionException(TaskErrorCode.AI_MIGRATION_NO_ENTRIES,
                    "当前报告没有可迁移条目 / No projectable entries", null);
        }
        if(sourcePublication!=null)context.publish(()->{
            repository.freezeProjectedItems(run.id(),projection.suggestionClass().stream().map(AiMigrationProjector.Item::id).toList());return null;
        });
        SourceRevisionView sourceRevision = sourceRepository.findById(input.sourceRevisionId())
                .orElseThrow(() -> new TaskExecutionException(TaskErrorCode.RESOURCE_NOT_FOUND, "源码版本不存在", null));
        if (!input.projectId().equals(sourceRevision.projectId()))
            throw new TaskExecutionException(TaskErrorCode.PROJECT_MISMATCH, "源码版本与项目不匹配 / Source revision belongs to another project", null);
        AiMigrationAgentRuntime.Executed executed;
        cn.rvport.backend.source.baseline.SourceRepairSession session=null;
        boolean validated=false;
        try (var source = fixedSources.prepare(sourceRevision)) {
            if(sourcePublication!=null)session=sourcePublication.begin(input,context);
            executed = agentRuntime.run(projection, source.sourceRoot(), input.selection(), context, run.id());
            if(executed.result().invalid() || executed.result().allMissing())throw new IOException("AGENT_OUTPUT_INVALID");
            if(sourcePublication!=null)sourcePublication.checkpoint(input,context,session,executed);
            validated=true;
        } catch (TaskExecutionException ex) {
            writeBackFailed(input, run, projection, context);
            throw ex;
        } catch (ApiException ex) {
            if(ex.code().startsWith("SOURCE_") || ex.code().startsWith("AI_MIGRATION_"))throw ex;
            throw new TaskExecutionException(TaskErrorCode.AI_MIGRATION_MODEL_NOT_CONFIGURED, ex.getMessage(), null);
        } catch (IOException ex) {
            context.log(cn.rvport.backend.task.TaskLogType.STDERR,
                    "AGENT_IO_FAILURE " + ex.getClass().getName() + ": " + ex.getMessage());
            writeBackFailed(input, run, projection, context);
            throw translate(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new TaskExecutionException(TaskErrorCode.HANDLER_FAILED, "迁移执行被中断", null);
        } finally {
            if(session!=null && !validated) {
                try {sourcePublication.abort(session,context);}
                catch(RuntimeException cleanup) {context.log(cn.rvport.backend.task.TaskLogType.STDERR,"SOURCE_AI_SESSION_RELEASE_DEFERRED");}
            }
        }
        complete(input,run,executed,context);
    }

    private void complete(AiMigrationInput input,AiMigrationRunView run,AiMigrationAgentRuntime.Executed executed,
            TaskExecutionContext context) {
        List<StoredArtifactView> artifacts = storeArtifacts(run, executed, context);
        Map<String, Object> summary = summary(executed);
        if(sourcePublication!=null) {
            summary.put("runViewVersion",1L);
            summary.put("artifactVersion",1L);
            summary.put("effectivePublicationVersion",1L);
            try {summary.put("sourcePublication",sourcePublication.publish(input,context));}
            catch(IOException ex) {throw translate(ex);}
            if(input.reportId()!=null) {
                @SuppressWarnings("unchecked") var publication=(Map<String,Object>)summary.get("sourcePublication");
                var entries=executed.result().entries().stream().map(entry->new MigrationStatusWriter.StatusEntry(entry.id(),stateOf(entry.status()))).toList();
                context.publish(()->{statusWriter.stage(input.reportId(),run.id(),1,publication,input.sourceRevisionId(),entries);return null;});
                summary.put("migrationProjectionState","PENDING");
            }
        }
        context.publish(() -> {
            repository.finish(run.id(), "SUCCEEDED", executed.result().expectedCount(),
                    executed.result().doneCount(), executed.result().noWorkNeededCount(),
                    executed.result().pendingCount(), summary);
            return null;
        });
        // 回写报告条目迁移状态（loop change 2.2）：失败不阻塞终态（D6），快照重建兜底
        if(sourcePublication!=null && input.reportId()!=null)
            context.publish(()->{statusWriter.apply(input.reportId(),run.id(),1);return null;});
        if(sourcePublication==null)writeBackStatuses(input, run, executed, context);
        archiveCandidateRegistrar.registerAiMigration(run, summary, artifacts);
    }

    private void validate(AiMigrationInput input, TaskExecutionContext context) {
        if (input == null || input.projectId() == null || !input.projectId().equals(context.task().projectId())) {
            throw new TaskExecutionException(TaskErrorCode.INPUT_INVALID, "AI 迁移任务输入非法", null);
        }
    }

    private static boolean sameVersion(Object value,long expected) {
        return value instanceof Number number && number.longValue()==expected;
    }

    private List<StoredArtifactView> storeArtifacts(AiMigrationRunView run, AiMigrationAgentRuntime.Executed executed,
            TaskExecutionContext context) {
        List<StoredArtifactView> artifacts = new ArrayList<>();
        try {
            Path diffFile = Files.createTempFile("ai-migration-diff-", ".patch");
            try {
                Files.write(diffFile, executed.diffPatch());
                artifacts.add(store(run, ARTIFACT_TYPE_DIFF, diffFile, "text/x-diff", ".patch", executed, context));
            } finally {
                Files.deleteIfExists(diffFile);
            }
            Path resultFile = Files.createTempFile("ai-migration-result-", ".json");
            try {
                Files.writeString(resultFile, resultJson(executed), StandardCharsets.UTF_8);
                artifacts.add(store(run, ARTIFACT_TYPE_RESULT, resultFile, "application/json", ".json", executed, context));
            } finally {
                Files.deleteIfExists(resultFile);
            }
            if (executed.sourceSnapshot() != null) {
                Path sourceFile = Files.createTempFile("ai-migration-source-", ".tar.gz");
                try {
                    Files.write(sourceFile, executed.sourceSnapshot());
                    artifacts.add(store(run, ARTIFACT_TYPE_SOURCE, sourceFile, "application/gzip", ".tar.gz",
                            executed, context));
                } finally {
                    Files.deleteIfExists(sourceFile);
                }
            }
            if (executed.patchSeries() != null) {
                Path seriesFile = Files.createTempFile("ai-migration-patch-series-", ".patch");
                try {
                    Files.write(seriesFile, executed.patchSeries());
                    artifacts.add(store(run, ARTIFACT_TYPE_PATCH_SERIES, seriesFile, "text/x-diff", ".patch",
                            executed, context));
                } finally {
                    Files.deleteIfExists(seriesFile);
                }
            }
        } catch (IOException ex) {
            throw new TaskExecutionException(TaskErrorCode.HANDLER_FAILED, "迁移产物写入失败", null);
        }
        return List.copyOf(artifacts);
    }

    private StoredArtifactView store(AiMigrationRunView run, String artifactType, Path file, String contentType,
            String extension, AiMigrationAgentRuntime.Executed executed, TaskExecutionContext context) throws IOException {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("itemCount", executed.result().expectedCount());
        summary.put("doneCount", executed.result().doneCount());
        summary.put("noWorkNeededCount", executed.result().noWorkNeededCount());
        summary.put("pendingCount", executed.result().pendingCount());
        if(sourcePublication!=null) {
            summary.put("artifactVersion",1L);
            return storedArtifactService.storeImmutable(new cn.rvport.backend.artifact.StoredArtifactCreateCommand(
                    run.projectId(),context.task().id(),StoredArtifactOwnerType.AI_MIGRATION,run.id(),artifactType+"_V1",
                    contentType,Files.readAllBytes(file),summary,extension),context);
        }
        return storedArtifactService.storeFile(run.projectId(), context.task().id(),
                StoredArtifactOwnerType.AI_MIGRATION, run.id(), artifactType, file, contentType, summary, extension,
                context);
    }

    private String resultJson(AiMigrationAgentRuntime.Executed executed) {
        var root = mapper.createObjectNode();
        root.put("schemaVersion", AiMigrationResultValidator.SCHEMA_VERSION);
        root.put("expectedCount", executed.result().expectedCount());
        root.put("missingCount", executed.result().missingCount());
        root.set("unknownIds", mapper.valueToTree(executed.result().unknownIds()));
        root.set("duplicateIds", mapper.valueToTree(executed.result().duplicateIds()));
        var entries = root.putArray("entries");
        for (AiMigrationResultValidator.Entry entry : executed.result().entries()) {
            var node = entries.addObject();
            node.put("id", entry.id());
            node.put("status", entry.status());
            if (entry.changeSummary() != null) {
                node.put("changeSummary", entry.changeSummary());
            }
            node.set("files", mapper.valueToTree(entry.files()));
            if (entry.reason() != null) {
                node.put("reason", entry.reason());
            }
        }
        return root.toString();
    }

    private Map<String, Object> summary(AiMigrationAgentRuntime.Executed executed) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("itemCount", executed.result().expectedCount());
        summary.put("doneCount", executed.result().doneCount());
        summary.put("noWorkNeededCount", executed.result().noWorkNeededCount());
        summary.put("pendingCount", executed.result().pendingCount());
        summary.put("missingCount", executed.result().missingCount());
        summary.put("unknownIds", executed.result().unknownIds());
        summary.put("duplicateIds", executed.result().duplicateIds());
        return summary;
    }

    /**
     * 把运行时的失败翻译为任务错误。只对"重试必然复现"的失败使用不可重试码；
     * 技能克隆失败、代理超时与代理异常退出可能是偶发的，保留为可重试的 HANDLER_FAILED。
     */
    /** SUCCEEDED 运行的逐条目状态回写（DONE/PENDING/NO_WORK_NEEDED 映射，已决事项 1）。 */
    private void writeBackStatuses(AiMigrationInput input, AiMigrationRunView run,
            AiMigrationAgentRuntime.Executed executed, TaskExecutionContext context) {
        if (input.reportId() == null) {
            return; // 兼容路径：旧运行无报告输入，不回写
        }
        try {
            List<MigrationStatusWriter.StatusEntry> entries = executed.result().entries().stream()
                    .map(entry -> new MigrationStatusWriter.StatusEntry(entry.id(), stateOf(entry.status())))
                    .toList();
            statusWriter.writeStatuses(input.reportId(), run.id(), entries);
        } catch (RuntimeException ex) {
            context.log(cn.rvport.backend.task.TaskLogType.STDERR,
                    "MIGRATION_STATUS_WRITE_FAILED " + ex.getMessage());
        }
    }

    /** 失败/取消运行：全部投影条目置 MIGRATION_FAILED。 */
    private void writeBackFailed(AiMigrationInput input, AiMigrationRunView run,
            AiMigrationProjector.Projection projection, TaskExecutionContext context) {
        // 生产路径由任务明确失败/取消后的协调器回写；瞬时 attempt 失败不改变报告。
        if(sourcePublication!=null)return;
        if (input.reportId() == null) {
            return;
        }
        try {
            List<String> ids = projection.suggestionClass().stream()
                    .map(AiMigrationProjector.Item::id).toList();
            statusWriter.writeFailed(input.reportId(), run.id(), ids);
        } catch (RuntimeException ex) {
            context.log(cn.rvport.backend.task.TaskLogType.STDERR,
                    "MIGRATION_STATUS_WRITE_FAILED " + ex.getMessage());
        }
    }

    private static String stateOf(String status) {
        return switch (status) {
            case "DONE" -> "MIGRATED";
            case "NO_WORK_NEEDED" -> "MIGRATION_NO_WORK";
            default -> "MIGRATION_PENDING";
        };
    }

    TaskExecutionException translate(IOException ex) {
        String message = ex.getMessage() == null ? "" : ex.getMessage();
        return switch (message) {
            case "AI_MIGRATION_MODEL_NOT_CONFIGURED" -> new TaskExecutionException(
                    TaskErrorCode.AI_MIGRATION_MODEL_NOT_CONFIGURED,
                    "模型配置缺少 Base URL / API Key / 模型名，请在「模型配置」补全后重试 / Model provider settings incomplete; complete Base URL, API key and model in Model Configuration", null);
            case "AI_MIGRATION_NO_ENTRIES" -> new TaskExecutionException(TaskErrorCode.AI_MIGRATION_NO_ENTRIES,
                    "当前扫描没有可迁移条目 / No projectable entries", null);
            case "AGENT_OUTPUT_INVALID" -> new TaskExecutionException(TaskErrorCode.AI_MIGRATION_OUTPUT_INVALID,
                    "迁移结果非法 / Invalid agent output", null);
            case "AI_MIGRATION_BASELINE_MODIFIED" -> nonRetryable(
                    "迁移基准在工作区中被改动，补丁不可信 / Migration baseline was modified in the workspace");
            case "AI_MIGRATION_INPUT_MODIFIED" -> nonRetryable(
                    "迁移输入在工作区中被改动 / Migration input was modified in the workspace");
            case "AI_MIGRATION_EXECUTOR_MODE_INVALID" -> nonRetryable(
                    "迁移执行器模式配置无效 / Invalid migration executor mode");
            case "AI_MIGRATION_EXECUTOR_UNAVAILABLE" -> nonRetryable(
                    "迁移执行器未配置 / Migration executor is not configured");
            case "AI_MIGRATION_SOURCE_PATH_UNSAFE" -> nonRetryable(
                    "迁移条目指向了源码目录之外的路径 / Migration entry points outside the source tree");
            case "AI_MIGRATION_SOURCE_SYMLINK" -> nonRetryable(
                    "迁移结果包含符号链接，补丁不可信 / Migration result contains symbolic links");
            case "AI_MIGRATION_DIFF_FAILED" -> nonRetryable(
                    "迁移补丁生成失败 / Failed to generate the migration patch");
            default -> new TaskExecutionException(TaskErrorCode.HANDLER_FAILED,
                    "迁移执行失败 / Migration execution failed: " + message, null);
        };
    }

    private static TaskExecutionException nonRetryable(String message) {
        return new TaskExecutionException(TaskErrorCode.AI_MIGRATION_NOT_RETRYABLE, message, null);
    }
}
