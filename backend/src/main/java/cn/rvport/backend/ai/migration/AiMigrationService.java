package cn.rvport.backend.ai.migration;

import cn.rvport.backend.agentruntime.AgentModelRuntimeConfig;
import cn.rvport.backend.audit.AuditLogService;
import cn.rvport.backend.artifact.StoredArtifactOwnerType;
import cn.rvport.backend.artifact.StoredArtifactRepository;
import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.artifact.StoredArtifactView;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.common.web.PageResponse;
import cn.rvport.backend.kb.KbScanRepository;
import cn.rvport.backend.kb.KbScanView;
import cn.rvport.backend.modelprofile.ModelExecutionSelection;
import cn.rvport.backend.modelprofile.ModelProfileService;
import cn.rvport.backend.modelprofile.ModelProfileStage;
import cn.rvport.backend.project.ProjectAccessService;
import cn.rvport.backend.source.SourceRepository;
import cn.rvport.backend.source.SourceRevisionView;
import cn.rvport.backend.task.RvPortTaskTypes;
import cn.rvport.backend.task.TaskCreateCommand;
import cn.rvport.backend.task.TaskResponse;
import cn.rvport.backend.task.TaskService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AiMigrationService {

    private final AiMigrationRepository repository;
    private final KbScanRepository kbScanRepository;
    private final SourceRepository sourceRepository;
    private final ProjectAccessService projectAccessService;
    private final TaskService taskService;
    private final ModelProfileService models;
    private final AuditLogService auditLogService;
    private final StoredArtifactRepository storedArtifactRepository;
    private final StoredArtifactService storedArtifactService;
    private final AiMigrationReportSource reportSource;
    private final AiMigrationVerifyRepository verifyRepository;
    private final AiMigrationOptimizeRepository optimizeRepository;
    private final AiMigrationWorkspaceGateway workspaceGateway;

    public AiMigrationService(AiMigrationRepository repository, KbScanRepository kbScanRepository,
            SourceRepository sourceRepository, ProjectAccessService projectAccessService, TaskService taskService,
            ModelProfileService models, AuditLogService auditLogService,
            StoredArtifactRepository storedArtifactRepository, StoredArtifactService storedArtifactService,
            AiMigrationReportSource reportSource, AiMigrationVerifyRepository verifyRepository,
            AiMigrationOptimizeRepository optimizeRepository, AiMigrationWorkspaceGateway workspaceGateway) {
        this.repository = repository;
        this.kbScanRepository = kbScanRepository;
        this.sourceRepository = sourceRepository;
        this.projectAccessService = projectAccessService;
        this.taskService = taskService;
        this.models = models;
        this.auditLogService = auditLogService;
        this.storedArtifactRepository = storedArtifactRepository;
        this.storedArtifactService = storedArtifactService;
        this.reportSource = reportSource;
        this.verifyRepository = verifyRepository;
        this.optimizeRepository = optimizeRepository;
        this.workspaceGateway = workspaceGateway;
    }

    @Transactional
    public TaskResponse create(UUID projectId, AiMigrationRequest request, UUID actorUserId, boolean superAdmin,
            HttpServletRequest httpRequest) {
        projectAccessService.requireProjectAccess(projectId, actorUserId, superAdmin);
        reportSource.lock(projectId);
        SourceRevisionView sourceRevision = sourceRepository.findActive(projectId)
                .orElseThrow(() -> badRequest("SOURCE_REVISION_ACTIVE_NOT_FOUND",
                        "项目没有可用的 active source revision / No active source revision"));
        // 输入源（change add-migration-report-loop）：报告是迁移的唯一权威输入源。
        // 资格判定与就绪接口同一数据源（spec：readiness 与发起迁移 SHALL 用同一套报告资格判断）。
        var readiness = reportSource.readiness(projectId).orElse(null);
        if (readiness == null) {
            throw badRequest("AI_MIGRATION_REPORT_REQUIRED",
                    "请先生成评估报告 / Generate the assessment report first");
        }
        if (readiness.projectableCount() == 0) {
            throw badRequest("AI_MIGRATION_NO_ENTRIES",
                    "当前报告没有可迁移条目 / The current report has no projectable entries");
        }
        // 报告是权威输入；KB 仅为可空溯源，不阻止专项分析报告驱动迁移。
        UUID scanRunId = kbScanRepository.findLatestSucceededRunBySourceRevision(projectId, sourceRevision.id())
                .map(KbScanView::id).orElse(null);
        AgentModelRuntimeConfig config = resolveStageBinding(actorUserId);

        ModelExecutionSelection selection = ModelExecutionSelection.from(actorUserId, config);
        // 运行 ID 先于任务生成：TaskMetadataResolver 从任务输入读取 migrationRunId 填 tasks.resource_id。
        UUID runId = UUID.randomUUID();
        Map<String, Object> inputSnapshot = new LinkedHashMap<>();
        inputSnapshot.put("projectId", projectId);
        inputSnapshot.put("scanRunId", scanRunId);
        inputSnapshot.put("reportId", readiness.reportId().toString());
        inputSnapshot.put("reportContextHash", readiness.contextHash());
        inputSnapshot.put("executionContext",Map.of("reportReviewRevision",readiness.reviewRevision(),
                "reportMigrationProjectionVersion",readiness.migrationProjectionVersion()));
        inputSnapshot.put("sourceRevisionId", sourceRevision.id());
        inputSnapshot.put("migrationRunId", runId.toString());
        inputSnapshot.put("selection", Map.of(
                "configurationUserId", selection.configurationUserId().toString(),
                "modelProfileId", selection.modelProfileId().toString(),
                "agentRuntimeId", selection.agentRuntimeId().toString()));

        TaskResponse task = taskService.create(new TaskCreateCommand(
                projectId,
                RvPortTaskTypes.AI_MIGRATION,
                inputSnapshot,
                actorUserId,
                null,
                "AI 迁移任务已创建"));
        repository.createRun(runId, projectId, scanRunId, sourceRevision.id(), task.id(),
                selection.modelProfileId(), selection.agentRuntimeId(), readiness.reportId(),
                readiness.contextHash());
        auditLogService.record(projectId, actorUserId, "kb.migration.create", "ai_migration_run", runId,
                Map.of("taskId", task.id(), "reportId", readiness.reportId()), httpRequest);
        return task;
    }

    @Transactional(readOnly = true)
    public PageResponse<AiMigrationResponse> list(UUID projectId, int page, int pageSize, UUID actorUserId,
            boolean superAdmin) {
        projectAccessService.requireProjectAccess(projectId, actorUserId, superAdmin);
        int normalizedPage = Math.max(page, 0);
        int normalizedSize = Math.min(Math.max(pageSize, 1), 100);
        long total = repository.countRuns(projectId);
        List<AiMigrationResponse> runs = repository.listRuns(projectId, normalizedPage * normalizedSize, normalizedSize)
                .stream()
                .map(run -> AiMigrationResponse.from(run, storedArtifactRepository.listByOwner(
                        StoredArtifactOwnerType.AI_MIGRATION, run.id())))
                .toList();
        return PageResponse.of(runs, normalizedPage, normalizedSize, total);
    }

    @Transactional(readOnly = true)
    public AiMigrationResponse detail(UUID runId, UUID actorUserId, boolean superAdmin) {
        AiMigrationRunView run = repository.findRun(runId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                        "迁移运行不存在 / Migration run not found"));
        projectAccessService.requireProjectAccess(run.projectId(), actorUserId, superAdmin);
        return AiMigrationResponse.from(run, storedArtifactRepository.listByOwner(
                StoredArtifactOwnerType.AI_MIGRATION, run.id()));
    }

    /** 迁移产物类型；artifactType 与 AiMigrationRuntimeService 入库时使用的值一致。 */
    public enum ArtifactKind {
        DIFF(AiMigrationRuntimeService.ARTIFACT_TYPE_DIFF, "migration-diff.patch", "text/x-diff"),
        RESULT(AiMigrationRuntimeService.ARTIFACT_TYPE_RESULT, "migration-result.json", "application/json"),
        SOURCE(AiMigrationRuntimeService.ARTIFACT_TYPE_SOURCE, "migration-source.tar.gz", "application/gzip"),
        PATCH_SERIES(AiMigrationRuntimeService.ARTIFACT_TYPE_PATCH_SERIES, "migration-patch-series.patch", "text/x-diff");

        private final String artifactType;
        private final String filename;
        private final String contentType;

        ArtifactKind(String artifactType, String filename, String contentType) {
            this.artifactType = artifactType;
            this.filename = filename;
            this.contentType = contentType;
        }

        public String artifactType() {
            return artifactType;
        }

        public String filename() {
            return filename;
        }

        public String contentType() {
            return contentType;
        }

        public static ArtifactKind fromPathValue(String value) {
            if (value == null) {
                return null;
            }
            String normalized = value.trim().toLowerCase();
            if (normalized.equals("diff") || normalized.equals("patch")) {
                return DIFF;
            }
            if (normalized.equals("result")) {
                return RESULT;
            }
            if (normalized.equals("source") || normalized.equals("snapshot")) {
                return SOURCE;
            }
            if (normalized.equals("series") || normalized.equals("patch-series")) {
                return PATCH_SERIES;
            }
            return null;
        }
    }

    public record DownloadableArtifact(
            String filename,
            String contentType,
            org.springframework.core.io.Resource resource) {
    }

    /** 页面内展示用的产物文本上限；超出部分截断并标记，完整内容走下载。 */
    static final int MAX_ARTIFACT_CONTENT_CHARS = 512 * 1024;

    public record ArtifactContent(
            @com.fasterxml.jackson.annotation.JsonProperty("kind") String kind,
            String filename,
            String content,
            boolean truncated) {

        public static ArtifactContent of(ArtifactKind kind, String filename, String content, boolean truncated) {
            return new ArtifactContent(kind == ArtifactKind.DIFF ? "diff" : "result", filename, content, truncated);
        }
    }

    /** 读取某次运行的迁移产物文本，供页面内展示；归属校验与下载一致。 */
    @Transactional(readOnly = true)
    public ArtifactContent artifactContent(UUID runId, ArtifactKind kind, UUID actorUserId, boolean superAdmin) {
        return artifactContent(runId,kind,actorUserId,superAdmin,null);
    }

    public ArtifactContent artifactContent(UUID runId,ArtifactKind kind,UUID actorUserId,boolean superAdmin,Long version) {
        DownloadableArtifact artifact = downloadArtifact(runId, kind, actorUserId, superAdmin,version);
        try {
            byte[] bytes = artifact.resource().getInputStream().readAllBytes();
            String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            if (text.length() <= MAX_ARTIFACT_CONTENT_CHARS) {
                return ArtifactContent.of(kind, artifact.filename(), text, false);
            }
            return ArtifactContent.of(kind, artifact.filename(),
                    text.substring(0, MAX_ARTIFACT_CONTENT_CHARS), true);
        } catch (java.io.IOException ex) {
            throw new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_ARTIFACT_NOT_FOUND",
                    "迁移产物不存在 / Migration artifact not found");
        }
    }

    /** 按类型下载某次运行的迁移产物；归属校验与详情一致，未知类型或产物缺失返回 404。 */
    @Transactional(readOnly = true)
    public DownloadableArtifact downloadArtifact(
            UUID runId, ArtifactKind kind, UUID actorUserId, boolean superAdmin) {
        return downloadArtifact(runId,kind,actorUserId,superAdmin,null);
    }

    @Transactional(readOnly = true)
    public DownloadableArtifact downloadArtifact(UUID runId,ArtifactKind kind,UUID actorUserId,boolean superAdmin,Long version) {
        AiMigrationRunView run = repository.findRun(runId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                        "迁移运行不存在 / Migration run not found"));
        projectAccessService.requireProjectAccess(run.projectId(), actorUserId, superAdmin);
        long latest=run.summary().get("artifactVersion") instanceof Number number?number.longValue():0;
        long selected=version==null?latest:version;
        if(selected<0 || (version!=null && selected<1) || selected>latest)
            throw new ApiException(HttpStatus.NOT_FOUND,"AI_MIGRATION_ARTIFACT_NOT_FOUND","产物版本不存在 / Artifact version not found");
        // 原始 Agent 结果始终是第一版；回滚不会伪造新的模型结论。
        String type=kind.artifactType()+(selected>0?"_V"+(kind==ArtifactKind.RESULT?1:selected):"");
        StoredArtifactView artifact = storedArtifactRepository.findByOwner(
                        StoredArtifactOwnerType.AI_MIGRATION, run.id(), type)
                // 升级前已经保存的原始制品等价于第一版，回滚不能覆盖或隐藏它们。
                .or(()->selected==1 || kind==ArtifactKind.RESULT && selected>0
                        ?storedArtifactRepository.findByOwner(StoredArtifactOwnerType.AI_MIGRATION,run.id(),kind.artifactType()):java.util.Optional.empty())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_ARTIFACT_NOT_FOUND",
                        "迁移产物不存在 / Migration artifact not found"));
        return new DownloadableArtifact(kind.filename(), kind.contentType(),
                storedArtifactService.download(artifact.id()).resource());
    }

    /**
     * 发起构建验证（change add-ai-migration-verification）：仅对 SUCCEEDED 且有 git 工作区的
     * 迁移运行放行；verifyRunId 先于任务创建生成并写入任务输入（TaskMetadataResolver 据此填
     * tasks.resource_id），同源写入 ai_migration_verify_runs。
     *
     * <p>修订 1（谱系化资格链）：verify 移出 SourceTaskGate 冻结组后，资格由 run 仓库自身
     * 谱系判定——ai-finish 产物提交存在 + migration_result.json 含 DONE 条目；人工编辑不再
     * 锁死发起。零改动迁移（无产物提交或全 NO_WORK_NEEDED）在发起时以
     * AI_MIGRATION_VERIFY_NOTHING_TO_VERIFY 拒绝（重跑结果相同，不可重试）。
     * inputSnapshot 保留 sourceRevisionId 键（历史兼容），gate 已不再消费。
     */
    @Transactional
    public TaskResponse createVerification(UUID projectId, UUID migrationRunId, UUID actorUserId, boolean superAdmin,
            HttpServletRequest httpRequest) {
        projectAccessService.requireProjectAccess(projectId, actorUserId, superAdmin);
        AiMigrationRunView run = repository.findRun(migrationRunId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                        "迁移运行不存在 / Migration run not found"));
        if (!run.projectId().equals(projectId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                    "迁移运行不存在 / Migration run not found");
        }
        if (!"SUCCEEDED".equals(run.status())) {
            throw badRequest("AI_MIGRATION_VERIFY_RUN_NOT_SUCCEEDED",
                    "仅对已成功的迁移运行发起构建验证 / Verification requires a succeeded migration run");
        }
        if (!workspaceGateway.gitRepoAvailable(migrationRunId)) {
            throw badRequest("AI_MIGRATION_VERIFY_WORKSPACE_UNAVAILABLE",
                    "该迁移运行无可用工作区（仅支持 git 模式运行）/ Migration workspace unavailable");
        }
        // 谱系资格链（修订 1）：ai-finish 提交是迁移真实产出过改动的锚点；缺失与"全 NO_WORK_NEEDED"
        // 同码合并——用户视角同为"该迁移无实际改动，无需验证"（计划预飞 Ruling）。
        if (!workspaceGateway.migrationArtifactCommitExists(migrationRunId)) {
            throw badRequest("AI_MIGRATION_VERIFY_NOTHING_TO_VERIFY",
                    "该迁移没有可验证的产物改动（无迁移提交）/ Nothing to verify for this migration");
        }
        List<String> entryStatuses = workspaceGateway.readMigrationEntryStatuses(migrationRunId);
        if (entryStatuses != null && entryStatuses.stream().noneMatch("DONE"::equals)) {
            throw badRequest("AI_MIGRATION_VERIFY_NOTHING_TO_VERIFY",
                    "该迁移没有可验证的产物改动（无 DONE 条目）/ Nothing to verify for this migration");
        }
        if (verifyRepository.hasActiveByMigrationRun(migrationRunId)) {
            throw new ApiException(HttpStatus.CONFLICT, "AI_MIGRATION_VERIFY_ALREADY_RUNNING",
                    "该迁移运行已有进行中的构建验证 / Verification already in progress");
        }
        UUID verifyRunId = UUID.randomUUID();
        Map<String, Object> inputSnapshot = new LinkedHashMap<>();
        inputSnapshot.put("projectId", projectId);
        inputSnapshot.put("verifyRunId", verifyRunId.toString());
        inputSnapshot.put("migrationRunId", migrationRunId.toString());
        // 谱系锚点：发起时的 run 仓库 HEAD 指纹（修订 1），供 Runtime summary 与修复通道定位新提交；
        // git 读失败（历史/损坏仓库）允许 null，不阻塞发起。
        inputSnapshot.put("verifiedHead", workspaceGateway.headHash(migrationRunId));
        // sourceRevisionId 键保留（历史兼容）；verify 已移出 SourceTaskGate.TYPES，gate 不再消费它做
        // baseline 锁定——资格由上方谱系链判定。
        inputSnapshot.put("sourceRevisionId",
                run.sourceRevisionId() == null ? null : run.sourceRevisionId().toString());
        TaskResponse task = taskService.create(new TaskCreateCommand(
                projectId, RvPortTaskTypes.AI_MIGRATION_VERIFY, inputSnapshot, actorUserId, null,
                "构建验证任务已创建"));
        verifyRepository.createRun(verifyRunId, projectId, migrationRunId, task.id());
        auditLogService.record(projectId, actorUserId, "ai.migration.verify.create", "ai_migration_verify_run",
                verifyRunId, Map.of("taskId", task.id(), "migrationRunId", migrationRunId), httpRequest);
        return task;
    }

    /**
     * 发起性能优化（迁移抽屉第三步）：资格链 = 迁移 SUCCEEDED + 最新构建验证 SUCCEEDED
     * （正确性收口是优化前置）+ 单飞行互斥（同 verify 的 hasActive 语义）。
     * optimizeRunId 先于任务创建生成并写入任务输入（TaskMetadataResolver 据此填 resource_id）。
     */
    @Transactional
    public TaskResponse createOptimization(UUID projectId, UUID migrationRunId, UUID actorUserId, boolean superAdmin,
            HttpServletRequest httpRequest) {
        projectAccessService.requireProjectAccess(projectId, actorUserId, superAdmin);
        AiMigrationRunView migrationRun = repository.findRun(migrationRunId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                        "迁移运行不存在 / Migration run not found"));
        if (!migrationRun.projectId().equals(projectId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                    "迁移运行不存在 / Migration run not found");
        }
        if (!"SUCCEEDED".equals(migrationRun.status())) {
            throw badRequest("AI_MIGRATION_OPTIMIZE_RUN_NOT_SUCCEEDED",
                    "仅对已成功的迁移运行发起性能优化 / Optimization requires a succeeded migration run");
        }
        // 优化前置：最新构建验证必须 SUCCEEDED（正确性收口是性能优化的正确性基线来源）
        UUID verifyRunId = optimizeRepository.latestSucceededVerifyRunIdByMigrationRun(migrationRunId)
                .orElseThrow(() -> badRequest("AI_MIGRATION_OPTIMIZE_VERIFY_NOT_SUCCEEDED",
                        "优化前置要求构建验证已成功 / Optimization requires a succeeded verification first"));
        if (optimizeRepository.hasActiveByMigrationRun(migrationRunId)) {
            throw new ApiException(HttpStatus.CONFLICT, "AI_MIGRATION_OPTIMIZE_ALREADY_RUNNING",
                    "该迁移运行已有进行中的性能优化 / Optimization already in progress");
        }
        // 模型快速失败（同 createMigration 的 resolveStageBinding 语义）：发起即拒绝未绑定阶段，
        // 否则任务落成 PENDING 后 worker 端 resolveModel 在 markRunning 前失败，run 永久 PENDING
        // 被 hasActiveByMigrationRun 判活跃 → 该迁移永久无法再次发起。
        resolveStageBinding(actorUserId);
        UUID optimizeRunId = UUID.randomUUID();
        Map<String, Object> inputSnapshot = new LinkedHashMap<>();
        inputSnapshot.put("projectId", projectId);
        inputSnapshot.put("optimizeRunId", optimizeRunId.toString());
        inputSnapshot.put("migrationRunId", migrationRunId.toString());
        inputSnapshot.put("verifyRunId", verifyRunId.toString());
        // 谱系锚点：发起时的 run 仓库 HEAD 指纹（同 verify 修订 1，供结果定位与审计）
        inputSnapshot.put("verifiedHead", workspaceGateway.headHash(migrationRunId));
        TaskResponse task = taskService.create(new TaskCreateCommand(
                projectId, RvPortTaskTypes.AI_MIGRATION_OPTIMIZE, inputSnapshot, actorUserId, null,
                "性能优化任务已创建"));
        optimizeRepository.createRun(optimizeRunId, projectId, migrationRunId, verifyRunId, task.id());
        auditLogService.record(projectId, actorUserId, "ai.migration.optimize.create", "ai_migration_optimize_run",
                optimizeRunId, Map.of("taskId", task.id(), "migrationRunId", migrationRunId,
                        "verifyRunId", verifyRunId), httpRequest);
        return task;
    }

    /** 某次迁移运行的历史性能优化列表（发起前校验 migrationRunId 归属 projectId，同 verify 链）。 */
    @Transactional(readOnly = true)
    public List<AiMigrationOptimizeResponse> listOptimizations(UUID projectId, UUID migrationRunId,
            UUID actorUserId, boolean superAdmin) {
        projectAccessService.requireProjectAccess(projectId, actorUserId, superAdmin);
        AiMigrationRunView migrationRun = repository.findRun(migrationRunId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                        "迁移运行不存在 / Migration run not found"));
        if (!migrationRun.projectId().equals(projectId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                    "迁移运行不存在 / Migration run not found");
        }
        return optimizeRepository.listByMigrationRun(migrationRunId).stream()
                .map(run -> AiMigrationOptimizeResponse.from(run, storedArtifactRepository.listByOwner(
                        StoredArtifactOwnerType.AI_MIGRATION_OPTIMIZE, run.id())))
                .toList();
    }

    /** 性能优化详情（按 optimizeRunId 反查项目归属后走 requireProjectAccess，同 verify 链）。 */
    @Transactional(readOnly = true)
    public AiMigrationOptimizeResponse getOptimization(UUID optimizeRunId, UUID actorUserId, boolean superAdmin) {
        AiMigrationOptimizeRunView run = optimizeRepository.findRun(optimizeRunId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_OPTIMIZE_RUN_NOT_FOUND",
                        "性能优化运行不存在 / Optimization run not found"));
        projectAccessService.requireProjectAccess(run.projectId(), actorUserId, superAdmin);
        return AiMigrationOptimizeResponse.from(run, storedArtifactRepository.listByOwner(
                StoredArtifactOwnerType.AI_MIGRATION_OPTIMIZE, run.id()));
    }

    /** 按产物类型下载某次性能优化运行的产物（归属校验同 getOptimization；未知类型 404）。 */
    @Transactional(readOnly = true)
    public DownloadableArtifact downloadOptimizationArtifact(UUID optimizeRunId, UUID actorUserId,
            boolean superAdmin) {
        AiMigrationOptimizeRunView run = optimizeRepository.findRun(optimizeRunId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_OPTIMIZE_RUN_NOT_FOUND",
                        "性能优化运行不存在 / Optimization run not found"));
        projectAccessService.requireProjectAccess(run.projectId(), actorUserId, superAdmin);
        StoredArtifactView artifact = storedArtifactRepository.findByOwner(
                        StoredArtifactOwnerType.AI_MIGRATION_OPTIMIZE, run.id(), "OPTIMIZE_RESULT")
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_ARTIFACT_NOT_FOUND",
                        "性能优化产物不存在 / Optimization artifact not found"));
        return new DownloadableArtifact("optimize_result.json", "application/json",
                storedArtifactService.download(artifact.id()).resource());
    }

    public List<AiMigrationVerifyResponse> listVerifications(UUID projectId, UUID migrationRunId, UUID actorUserId,
            boolean superAdmin) {
        projectAccessService.requireProjectAccess(projectId, actorUserId, superAdmin);
        // migrationRunId 归属校验（Task 2 审查挂账 minor）：跨项目 run 一律 404，不泄露存在性
        AiMigrationRunView migrationRun = repository.findRun(migrationRunId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                        "迁移运行不存在 / Migration run not found"));
        if (!migrationRun.projectId().equals(projectId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                    "迁移运行不存在 / Migration run not found");
        }
        return verifyRepository.listByMigrationRun(migrationRunId).stream()
                .map(run -> AiMigrationVerifyResponse.from(run, storedArtifactRepository.listByOwner(
                        StoredArtifactOwnerType.AI_MIGRATION, run.id())))
                .toList();
    }

    @Transactional(readOnly = true)
    public AiMigrationVerifyResponse getVerification(UUID verifyRunId, UUID actorUserId, boolean superAdmin) {
        AiMigrationVerifyRunView run = verifyRepository.findRun(verifyRunId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_VERIFY_RUN_NOT_FOUND",
                        "构建验证运行不存在 / Verification run not found"));
        projectAccessService.requireProjectAccess(run.projectId(), actorUserId, superAdmin);
        return AiMigrationVerifyResponse.from(run, storedArtifactRepository.listByOwner(
                StoredArtifactOwnerType.AI_MIGRATION, run.id()));
    }

    /** 构建验证产物类型：verify_result.json / scan_result.json 副本 / 验证报告包（Task 5 三产物）。 */
    public enum VerifyArtifactKind {
        VERIFY_RESULT(AiMigrationVerifyArtifacts.ARTIFACT_TYPE_VERIFY_RESULT, "verify-result.json", "application/json"),
        VERIFY_SCAN_RESULT(AiMigrationVerifyArtifacts.ARTIFACT_TYPE_VERIFY_SCAN_RESULT, "verify-scan-result.json", "application/json"),
        VERIFY_REPORT(AiMigrationVerifyArtifacts.ARTIFACT_TYPE_VERIFY_REPORT, "verify-report.tar.gz", "application/gzip");

        private final String artifactType;
        private final String filename;
        private final String contentType;

        VerifyArtifactKind(String artifactType, String filename, String contentType) {
            this.artifactType = artifactType;
            this.filename = filename;
            this.contentType = contentType;
        }

        public String artifactType() {
            return artifactType;
        }

        public String filename() {
            return filename;
        }

        public String contentType() {
            return contentType;
        }

        /** 路由 kind 字符串 → 枚举；未知值 404（与迁移 requireArtifactKind 形态一致）。 */
        public static VerifyArtifactKind of(String kind) {
            for (VerifyArtifactKind value : values()) {
                if (value.name().equalsIgnoreCase(kind)) {
                    return value;
                }
            }
            return null;
        }
    }

    /**
     * 按类型下载某次构建验证运行的产物（review fix round 2：计划 Task 6 承诺的 VERIFY_REPORT
     * 下载链接落到后端）。归属校验与 getVerification 一致（verifyRunId 反查项目后
     * requireProjectAccess）；owner=AI_MIGRATION、owner_id=verifyRunId、artifactType 带 _V1
     * 版本后缀（AiMigrationVerifyArtifacts.store 的入库形态），未知类型或产物缺失返回 404。
     */
    @Transactional(readOnly = true)
    public DownloadableArtifact downloadVerificationArtifact(
            UUID verifyRunId, VerifyArtifactKind kind, UUID actorUserId, boolean superAdmin) {
        AiMigrationVerifyRunView run = verifyRepository.findRun(verifyRunId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_VERIFY_RUN_NOT_FOUND",
                        "构建验证运行不存在 / Verification run not found"));
        projectAccessService.requireProjectAccess(run.projectId(), actorUserId, superAdmin);
        StoredArtifactView artifact = storedArtifactRepository.findByOwner(
                        StoredArtifactOwnerType.AI_MIGRATION, run.id(), kind.artifactType() + "_V1")
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_ARTIFACT_NOT_FOUND",
                        "构建验证产物不存在 / Verification artifact not found"));
        return new DownloadableArtifact(kind.filename(), kind.contentType(),
                storedArtifactService.download(artifact.id()).resource());
    }

    AgentModelRuntimeConfig resolveStageBinding(UUID actorUserId) {
        try {
            return models.resolveAgentForStage(ModelProfileStage.AI_MIGRATION, actorUserId);
        } catch (ApiException ex) {
            throw badRequest("AI_MIGRATION_MODEL_NOT_CONFIGURED",
                    "未绑定 AI 迁移阶段模型 / Bind a model profile for the AI migration stage first");
        }
    }

    private ApiException badRequest(String code, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }
}
