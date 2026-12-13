package cn.rvport.backend.ai.enhancement;

import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerService;
import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.report.review.ReportEnhancementSuggestion;
import cn.rvport.backend.task.RvPortTaskTypes;
import cn.rvport.backend.task.TaskService;
import cn.rvport.backend.task.TaskCreateCommand;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 独立增强扫描服务（add-ai-enhancement-scan-task 合同 1.3/2.x/3.x）：
 * 发起守卫（SUCCEEDED KB 扫描 + 单飞行互斥）→ 投影 → 执行器运行 → 桥接落库。
 */
@Service
public class AiEnhancementScanService {

    private final AiEnhancementScanRepository repository;
    private final TaskService taskService;
    private final AiEnhancementScanRuntime runtime;
    private final ReportEnhancementBridge bridge;
    private final StoredArtifactService artifacts;
    private final DSLContext dsl;
    private final ObjectMapper mapper;
    private final AiMigrationExecutorProperties executorProperties;
    private final cn.rvport.backend.modelprofile.ModelProfileService models;

    public AiEnhancementScanService(AiEnhancementScanRepository repository, TaskService taskService,
            AiEnhancementScanRuntime runtime, ReportEnhancementBridge bridge, StoredArtifactService artifacts,
            DSLContext dsl, ObjectMapper mapper, AiMigrationExecutorProperties executorProperties,
            cn.rvport.backend.modelprofile.ModelProfileService models) {
        this.repository = repository;
        this.taskService = taskService;
        this.runtime = runtime;
        this.bridge = bridge;
        this.artifacts = artifacts;
        this.dsl = dsl;
        this.mapper = mapper;
        this.executorProperties = executorProperties;
        this.models = models;
    }

    /** 发起（合同 1.3）：SUCCEEDED KB 扫描 + 单飞行互斥；创建任务与运行记录。 */
    @Transactional
    public Map<String, Object> create(UUID projectId, UUID scanRunId, UUID actor) {
        var scan = dsl.fetchOne("""
                select r.id, r.project_id, r.status, r.source_revision_id from kb_scan_runs r where r.id=?
                """, scanRunId);
        if (scan == null || !projectId.equals(scan.get("project_id", UUID.class))) {
            throw new ApiException(HttpStatus.NOT_FOUND, "KB_SCAN_RUN_NOT_FOUND",
                    "知识库扫描运行不存在", Map.of("messageEn", "KB scan run not found"));
        }
        if (!"SUCCEEDED".equals(scan.get("status", String.class))) {
            throw conflict("AI_ENHANCE_SCAN_SCAN_NOT_SUCCEEDED");
        }
        if (repository.hasActiveByScanRun(scanRunId)) {
            throw conflict("AI_ENHANCE_SCAN_ALREADY_RUNNING");
        }
        UUID runId = UUID.randomUUID();
        Map<String, Object> inputSnapshot = new LinkedHashMap<>();
        inputSnapshot.put("projectId", projectId.toString());
        inputSnapshot.put("runId", runId.toString());
        inputSnapshot.put("scanRunId", scanRunId.toString());
        inputSnapshot.put("sourceRevisionId", scan.get("source_revision_id") == null ? null
                : String.valueOf(scan.get("source_revision_id")));
        var task = taskService.create(new TaskCreateCommand(projectId, RvPortTaskTypes.AI_ENHANCE_SCAN,
                inputSnapshot, actor, null, "AI 增强扫描任务已创建"));
        repository.createRun(runId, projectId, scanRunId, task.id(),
                scan.get("source_revision_id") == null ? null : scan.get("source_revision_id", UUID.class), actor);
        return Map.of("taskId", task.id(), "runId", runId);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> detail(UUID projectId, UUID runId, UUID actor, boolean superAdmin) {
        var run = repository.findRun(runId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                "AI_ENHANCE_SCAN_RUN_NOT_FOUND", "增强扫描运行不存在", Map.of()));
        if (!projectId.equals(run.get("projectId"))) {
            throw new ApiException(HttpStatus.NOT_FOUND, "AI_ENHANCE_SCAN_RUN_NOT_FOUND",
                    "增强扫描运行不存在", Map.of());
        }
        return run;
    }

    /** 执行（合同 2.x/3.x）：投影 → 执行器 → 桥接落库，返回桥接建议数。 */
    public int execute(AiEnhancementScanInput input, TaskExecutionContext context) throws IOException, InterruptedException {
        var run = repository.findRun(input.runId()).orElseThrow(() -> new IllegalStateException(
                "AI_ENHANCE_SCAN_RUN_LOOKUP_EMPTY runId=" + input.runId() + " repo=" + repository.getClass().getSimpleName()));
        context.throwIfCancellationRequested();
        repository.markRunning(input.runId());
        // 模型凭据：REPORT_AI_REVIEW 阶段绑定（与 AI_ENHANCED 报告链同源）。起容器之前
        // 校验三要素，缺失即业务错误快速失败（对照 AiMigrationAgentRuntime 的 NOT_CONFIGURED 模式）。
        var config = resolveStageModel(context.task().createdBy(), context.task().projectId());
        var modelEnvironment = Map.of(
                "API_KEY", config.model().apiKey(),
                "MODEL", config.model().model(),
                "BASE_URL", config.model().baseUrl());
        context.log(cn.rvport.backend.task.TaskLogType.STDOUT,
                "MODEL_EXECUTION stage=REPORT_AI_REVIEW modelProfileId=" + config.modelProfile().getId());
        // 投影：SCAN_RESULT_JSON artifact → /app/input/scan-result.json
        byte[] scanResult = loadScanResult(input.scanRunId());
        UUID workspaceId = UUID.randomUUID();
        Path workspace = Path.of(executorProperties.workspaceRoot(), "enhancement-" + workspaceId);
        Path sourceSnapshot = locateSourceSnapshot(input);
        runtime.projectInput(workspace, scanResult, sourceSnapshot);
        try {
            Path resultFile = runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(context.task().id(), input.runId()),
                    context, ExecutorContainerService.CancellationToken.none(), modelEnvironment);
            // 桥接：enhance-review extensions → 建议表（PROPOSED 覆盖语义）
            JsonNode enhanced;
            try {
                enhanced = mapper.readTree(java.nio.file.Files.readString(resultFile));
            } catch (IOException parseFailure) {
                throw new IOException("AI_ENHANCE_SCAN_OUTPUT_INVALID", parseFailure);
            }
            var findings = new java.util.ArrayList<JsonNode>();
            enhanced.path("findings").forEach(findings::add);
            var bridged = bridge.bridge(input.runId(), findings);
            var inserts = bridge.newFindings(enhanced,
                    findings.stream().map(f -> f.path("id").asText()).toList());
            context.publish(() -> {
                markSucceededWithInserts(input.runId(), resultFile, findings, inserts);
                return null;
            });
            context.progress(100, "增强扫描完成 " + bridged.removedCount() + " 剔除 / " + bridged.keepCount() + " 保留 / "
                    + inserts.size() + " 新增候选");
            return bridged.removedCount() + bridged.keepCount() + inserts.size();
        } catch (IOException | InterruptedException failure) {
            String code = failure.getMessage() != null && failure.getMessage().startsWith("AI_ENHANCE_SCAN")
                    ? failure.getMessage().split(" ")[0] : "AI_ENHANCE_SCAN_INTERNAL_ERROR";
            try {
                context.publish(() -> {
                    repository.markFinished(input.runId(), "FAILED", code, false, null);
                    return null;
                });
            } catch (RuntimeException ignored) {
                // 发布失败不掩盖原始失败
            }
            throw failure;
        }
    }

    private void markSucceededWithInserts(UUID runId, Path resultFile, List<JsonNode> findings,
            List<ReportEnhancementSuggestion> inserts) {
        repository.markFinished(runId, "SUCCEEDED", null, true, null);
        // INSERT 建议的完整 finding 体已在 adjustment JSON；产物文件本身入 stored_artifacts 由归档候选机制覆盖
    }

    /** REPORT_AI_REVIEW 阶段绑定解析 + 三要素校验（对照 ReportReviewGenerationService.ai / AiMigrationService.resolveStageBinding）。 */
    private cn.rvport.backend.agentruntime.AgentModelRuntimeConfig resolveStageModel(UUID actor, UUID project) throws IOException {
        cn.rvport.backend.agentruntime.AgentModelRuntimeConfig config;
        try {
            config = models.resolveAgentForStage(cn.rvport.backend.modelprofile.ModelProfileStage.REPORT_AI_REVIEW, actor);
        } catch (ApiException ex) {
            throw new IOException("AI_ENHANCE_SCAN_MODEL_NOT_CONFIGURED stage=REPORT_AI_REVIEW code=" + ex.code());
        }
        if (config == null) {
            throw new IOException("AI_ENHANCE_SCAN_MODEL_NOT_CONFIGURED stage=REPORT_AI_REVIEW reason=unresolved");
        }
        var model = config.model();
        if (model == null || isBlank(model.baseUrl()) || isBlank(model.apiKey()) || isBlank(model.model())) {
            throw new IOException("AI_ENHANCE_SCAN_MODEL_NOT_CONFIGURED stage=REPORT_AI_REVIEW reason=incomplete");
        }
        return config;
    }

    private static boolean isBlank(String value) { return value == null || value.isBlank(); }

    private byte[] loadScanResult(UUID scanRunId) throws java.io.IOException {
        var row = dsl.fetchOne("""
                select stored_artifact_id from kb_scan_artifacts
                where scan_run_id=? and artifact_type='SCAN_RESULT_JSON' and stored_artifact_id is not null
                """, scanRunId);
        if (row == null) {
            throw new ApiException(HttpStatus.CONFLICT, "AI_ENHANCE_SCAN_SCAN_RESULT_MISSING",
                    "扫描运行无 SCAN_RESULT_JSON 产物", Map.of());
        }
        try (var in = artifacts.download(row.get("stored_artifact_id", UUID.class)).resource().getInputStream()) {
            return in.readAllBytes();
        } catch (java.io.IOException ex) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "AI_ENHANCE_SCAN_SCAN_RESULT_UNREADABLE",
                    "扫描产物读取失败", Map.of());
        }
    }

    private Path locateSourceSnapshot(AiEnhancementScanInput input) {
        // 源码快照：SourceRevision → workspace 目录（照报告复核快照布局）。缺省 null（技能仅用内嵌 context）
        var row = dsl.fetchOne("""
                select w.repository_path from source_workspaces w
                join source_revisions r on r.id=? where w.project_id=r.project_id and w.state='READY'
                """, input.sourceRevisionId());
        if (row == null) return null;
        Path repo = Path.of(row.get("repository_path", String.class));
        return Files.isDirectory(repo) ? repo : null;
    }

    private static ApiException conflict(String code) {
        return new ApiException(HttpStatus.CONFLICT, code, "增强扫描任务状态冲突 / Enhancement scan state conflict");
    }
}
