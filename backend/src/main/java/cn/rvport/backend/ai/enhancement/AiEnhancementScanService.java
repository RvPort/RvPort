package cn.rvport.backend.ai.enhancement;

import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.ai.migration.executor.ExecutorContainerService;
import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.common.error.ApiException;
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
    private final StoredArtifactService artifacts;
    private final DSLContext dsl;
    private final ObjectMapper mapper;
    private final AiMigrationExecutorProperties executorProperties;
    private final cn.rvport.backend.modelprofile.ModelProfileService models;

    /** bridge 参数保留（Spring 装配兼容）；独立链落库走产物 artifact 通道（0148），不再写建议表。 */
    public AiEnhancementScanService(AiEnhancementScanRepository repository, TaskService taskService,
            AiEnhancementScanRuntime runtime, @SuppressWarnings("unused") ReportEnhancementBridge bridge,
            StoredArtifactService artifacts, DSLContext dsl, ObjectMapper mapper,
            AiMigrationExecutorProperties executorProperties,
            cn.rvport.backend.modelprofile.ModelProfileService models) {
        this.repository = repository;
        this.taskService = taskService;
        this.runtime = runtime;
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

        UUID workspaceId = UUID.randomUUID();
        Path workspace = Path.of(executorProperties.workspaceRoot(), "enhancement-" + workspaceId);
        try {
            prepare(input,workspace,context);
            Path resultFile = runtime.execute(workspace, new AiEnhancementScanRuntime.UUIDs(context.task().id(), input.runId()),
                    context, ExecutorContainerService.CancellationToken.none(), modelEnvironment);
            // 产物落 stored_artifacts（独立链不写建议表：report_id/item_id FK 指向报告域，
            // 增强扫描时报告尚不存在——真机 FK 违规教训；建议由 AI_ENHANCED 报告生成时投影产物产生）。
            var enhanced=EnhancementStream.read(resultFile,mapper,false);
            int total=enhanced.total(), reviewed=enhanced.reviewed();
            var summary = new LinkedHashMap<String, Object>();
            summary.put("findings", total);
            summary.put("reviewed", reviewed);
            summary.put("scanRunId", input.scanRunId().toString());
            var artifact = Files.size(resultFile)>65536
                    ? artifacts.storeFile(input.projectId(),context.task().id(),
                        cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_ENHANCE_SCAN,input.runId(),RESULT_ARTIFACT_TYPE,
                        resultFile,"application/json",summary,"json",context)
                    : artifacts.store(new cn.rvport.backend.artifact.StoredArtifactCreateCommand(
                    input.projectId(), context.task().id(), cn.rvport.backend.artifact.StoredArtifactOwnerType.AI_ENHANCE_SCAN,
                    input.runId(), RESULT_ARTIFACT_TYPE, "application/json", smallFile(resultFile),
                    Map.copyOf(summary), "json"), context);
            UUID artifactId = artifact.id();
            context.publish(() -> {
                markSucceededWithInserts(input.runId(), resultFile, null, artifactId);
                return null;
            });
            context.progress(100, "增强扫描完成 " + reviewed + "/" + total + " 条目已审核，产物已归档");
            return reviewed;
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
        } finally {
            if (Files.isDirectory(workspace)) {
                try (var paths=Files.walk(workspace)) {
                    paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
                }
            }
        }
    }

    private static byte[] smallFile(Path path) throws IOException {
        try (var in=Files.newInputStream(path)) {
            byte[] bytes=in.readNBytes(65537);
            if (bytes.length>65536) throw new IOException("AI_ENHANCE_SCAN_OUTPUT_INVALID");
            return bytes;
        }
    }

    /** 增强产物 artifact 类型（stored_artifacts.artifact_type，0148 owner_type 扩 AI_ENHANCE_SCAN）。 */
    static final String RESULT_ARTIFACT_TYPE = "SCAN_RESULT_ENHANCED_JSON";

    private void markSucceededWithInserts(UUID runId, Path resultFile, List<JsonNode> findings, UUID artifactId) {
        repository.markFinished(runId, "SUCCEEDED", null, true, artifactId);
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

    private void prepare(AiEnhancementScanInput task,Path workspace,TaskExecutionContext context) throws IOException {
        UUID scanRunId=task.scanRunId();
        var row = dsl.fetchOne("""
                select stored_artifact_id,schema_version from kb_scan_artifacts
                where scan_run_id=? and artifact_type='SCAN_RESULT_JSON' and stored_artifact_id is not null
                """, scanRunId);
        if (row == null) {
            throw new ApiException(HttpStatus.CONFLICT, "AI_ENHANCE_SCAN_SCAN_RESULT_MISSING",
                    "扫描运行无 SCAN_RESULT_JSON 产物", Map.of());
        }
        try (var in = artifacts.download(row.get("stored_artifact_id", UUID.class)).resource().getInputStream()) {
            Path root=locateSourceSnapshot(task);
            if ("3.0".equals(row.get("schema_version",String.class))) {
                if (root==null) throw new IOException("AI_ENHANCE_SCAN_SOURCE_MISSING");
                runtime.projectInput(workspace,new byte[0],root);
                var header=cn.rvport.backend.report.review.ExecutorEnhancementProjector.skeleton(in,mapper);
                writeStandalone(task,workspace,header,context);
            } else {
                byte[] prefix=in.readNBytes(65536);
                runtime.projectInput(workspace,prefix,root);
                if (prefix.length==65536) {
                    try (var target=Files.newOutputStream(workspace.resolve("input/scan-result.json"),
                            java.nio.file.StandardOpenOption.APPEND)) {
                        in.transferTo(target);
                    }
                }
            }
        } catch (java.io.IOException ex) {
            if (ex.getMessage()!=null && ex.getMessage().startsWith("AI_ENHANCE_SCAN")) throw ex;
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "AI_ENHANCE_SCAN_SCAN_RESULT_UNREADABLE",
                    "扫描产物读取失败", Map.of());
        }
    }

    private void writeStandalone(AiEnhancementScanInput task,Path workspace,
            com.fasterxml.jackson.databind.node.ObjectNode header, TaskExecutionContext context) throws IOException {
        var version=dsl.fetchOptional("""
                select id,finding_count,source_manifest_sha256 from kb_result_versions
                where scan_run_id=? and source_revision_id=? and project_id=? and state='PUBLISHED' and schema_version='3.0'
                """,task.scanRunId(),task.sourceRevisionId(),task.projectId())
                .orElseThrow(()->new IOException("AI_ENHANCE_SCAN_VERSION_MISMATCH"));
        UUID id=version.get("id",UUID.class);
        if (!"3.0".equals(header.path("schemaVersion").asText()) ||
                !header.at("/scan/sourceManifestSha256").asText().equals(version.get("source_manifest_sha256",String.class)))
            throw new IOException("AI_ENHANCE_SCAN_VERSION_MISMATCH");
        header.put("schemaVersion","2.0");
        ((com.fasterxml.jackson.databind.node.ObjectNode)header.get("scan")).remove("sourceManifestSha256");
        var reader=new cn.rvport.backend.kb.KbEvidenceReader(dsl,mapper);
        try (var output=mapper.getFactory().createGenerator(workspace.resolve("input/scan-result.json").toFile(),
                com.fasterxml.jackson.core.JsonEncoding.UTF8)) {
            var adapter=new cn.rvport.backend.kb.KbSkillWriter(output,workspace.resolve("source"),reader,id);
            output.writeStartObject();
            for (var pair:header.properties()) output.writeObjectField(pair.getKey(),pair.getValue());
            output.writeArrayFieldStart("findings");
            long count=0;
            while (count<version.get("finding_count",Long.class)) {
                context.throwIfCancellationRequested();
                var selected=dsl.fetch("""
                    select finding_id,scanner_id from kb_finding_index
                    where version_id=? and ordinal>=? order by ordinal limit 128
                    """,id,count);
                if (selected.isEmpty()) throw new IOException("AI_ENHANCE_SCAN_VERSION_MISMATCH");
                for (var entry:selected) {
                    var finding=reader.reconstruct(id,entry.get("finding_id",UUID.class),false);
                    if (!entry.get("scanner_id").equals(finding.get("id"))) throw new IOException("AI_ENHANCE_SCAN_VERSION_MISMATCH");
                    adapter.write(finding);
                    count++;
                }
            }
            output.writeEndArray();
            output.writeEndObject();
        }
    }

    private Path locateSourceSnapshot(AiEnhancementScanInput input) {
        // 源码快照：SourceRevision → workspace 目录（照报告复核快照布局）。缺省 null（技能仅用内嵌 context）
        var row = dsl.fetchOne("""
                select r.working_copy_path as repository_path from source_revisions r
                where r.id=?
                """, input.sourceRevisionId());
        if (row == null) return null;
        Path repo = Path.of(row.get("repository_path", String.class));
        return Files.isDirectory(repo) ? repo : null;
    }

    private static ApiException conflict(String code) {
        return new ApiException(HttpStatus.CONFLICT, code, "增强扫描任务状态冲突 / Enhancement scan state conflict");
    }
}
