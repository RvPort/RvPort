package cn.rvport.backend.ai.migration;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.common.web.ApiResponse;
import cn.rvport.backend.common.web.PageResponse;
import cn.rvport.backend.common.web.TraceIdFilter;
import cn.rvport.backend.security.RvPortUserPrincipal;
import cn.rvport.backend.task.TaskResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import java.io.IOException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
public class AiMigrationController {

    private final AiMigrationService aiMigrationService;
    private final AiMigrationHistoryService historyService;
    private final AiMigrationVerifyFixService verifyFixService;
    private final AiMigrationOptimizeDiffService optimizeDiffService;
    private final VerifyReportPublisher reportPublisher;

    public AiMigrationController(AiMigrationService aiMigrationService, AiMigrationHistoryService historyService,
            AiMigrationVerifyFixService verifyFixService, AiMigrationOptimizeDiffService optimizeDiffService,
            VerifyReportPublisher reportPublisher) {
        this.aiMigrationService = aiMigrationService;
        this.historyService = historyService;
        this.verifyFixService = verifyFixService;
        this.optimizeDiffService = optimizeDiffService;
        this.reportPublisher = reportPublisher;
    }

    /** 读取验证报告（修订 5）：run 仓库 source/docs/verification/ 下各目标的 report.md/coverage.txt。 */
    @org.springframework.web.bind.annotation.GetMapping(
            "/api/ai-migrations/verifications/{verifyRunId}/reports")
    public ApiResponse<java.util.List<VerifyReportPublisher.VerificationReportView>> verifyReports(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID verifyRunId,
            jakarta.servlet.http.HttpServletRequest request
    ) {
        try {
            return ApiResponse.ok(
                    reportPublisher.readReportsFor(verifyRunId, principal.id(), principal.superAdmin()),
                    cn.rvport.backend.common.web.TraceIdFilter.currentTraceId(request));
        } catch (IOException | InterruptedException readFailure) {
            if (readFailure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return ApiResponse.ok(java.util.List.of(),
                    cn.rvport.backend.common.web.TraceIdFilter.currentTraceId(request));
        }
    }

    /** 发起构建验证（change add-ai-migration-verification）：仅对 SUCCEEDED 迁移运行放行，返回任务。 */
    @PostMapping("/api/projects/{projectId}/ai-migrations/{migrationRunId}/verification")
    public ApiResponse<TaskResponse> createVerification(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID projectId,
            @PathVariable UUID migrationRunId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                aiMigrationService.createVerification(projectId, migrationRunId, principal.id(),
                        principal.superAdmin(), request),
                TraceIdFilter.currentTraceId(request));
    }

    /** 发起性能优化（三步流程第③步）：前置=迁移 SUCCEEDED + 最新构建验证 SUCCEEDED，返回任务。 */
    @PostMapping("/api/projects/{projectId}/ai-migrations/{migrationRunId}/optimization")
    public ApiResponse<TaskResponse> createOptimization(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID projectId,
            @PathVariable UUID migrationRunId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                aiMigrationService.createOptimization(projectId, migrationRunId, principal.id(),
                        principal.superAdmin(), request),
                TraceIdFilter.currentTraceId(request));
    }

    /** 某次迁移运行的历史构建验证列表（发起前校验 migrationRunId 归属 projectId）。 */
    @GetMapping("/api/projects/{projectId}/ai-migrations/{migrationRunId}/verifications")
    public ApiResponse<java.util.List<AiMigrationVerifyResponse>> listVerifications(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID projectId,
            @PathVariable UUID migrationRunId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                aiMigrationService.listVerifications(projectId, migrationRunId, principal.id(),
                        principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    /** 某次迁移运行的历史性能优化列表（三步流程第③步数据源）。 */
    @GetMapping("/api/projects/{projectId}/ai-migrations/{migrationRunId}/optimizations")
    public ApiResponse<java.util.List<AiMigrationOptimizeResponse>> listOptimizations(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID projectId,
            @PathVariable UUID migrationRunId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                aiMigrationService.listOptimizations(projectId, migrationRunId, principal.id(),
                        principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    /** 性能优化详情（按 optimizeRunId 反查项目归属后走 requireProjectAccess）。 */
    @GetMapping("/api/ai-migrations/optimizations/{optimizeRunId}")
    public ApiResponse<AiMigrationOptimizeResponse> optimizationDetail(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID optimizeRunId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                aiMigrationService.getOptimization(optimizeRunId, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    /** 性能优化产物下载（OPTIMIZE_RESULT：optimize_result.json）。 */
    @GetMapping("/api/ai-migrations/optimizations/{optimizeRunId}/optimize-result")
    public ResponseEntity<org.springframework.core.io.Resource> downloadOptimizationArtifact(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID optimizeRunId
    ) {
        AiMigrationService.DownloadableArtifact artifact =
                aiMigrationService.downloadOptimizationArtifact(optimizeRunId, principal.id(), principal.superAdmin());
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"" + artifact.filename() + "\"")
                .contentType(org.springframework.http.MediaType.parseMediaType(artifact.contentType()))
                .body(artifact.resource());
    }

    /** 性能优化 diff 预览（第③步审查）：appliedCommit 相对父提交的改动。归属校验同详情。 */
    @GetMapping("/api/ai-migrations/optimizations/{optimizeRunId}/optimize-diff")
    public ApiResponse<AiMigrationOptimizeDiffService.OptimizeDiffView> optimizeDiff(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID optimizeRunId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                optimizeDiffService.optimizeDiff(optimizeRunId, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    /** 构建验证详情（按 verifyRunId 反查项目归属后走 requireProjectAccess）。 */
    @GetMapping("/api/ai-migrations/verifications/{verifyRunId}")
    public ApiResponse<AiMigrationVerifyResponse> verificationDetail(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID verifyRunId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                aiMigrationService.getVerification(verifyRunId, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    /** 构建验证修复 diff 预览（修订 1：verifiedHead..HEAD 区间的修复提交提取）。归属校验同详情。 */
    @GetMapping("/api/ai-migrations/verifications/{verifyRunId}/fix-diff")
    public ApiResponse<AiMigrationVerifyFixService.FixDiffView> fixDiff(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID verifyRunId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                verifyFixService.fixDiff(verifyRunId, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    /**
     * 发布验证修复到项目工作区（修订 1 切片 2）：VERIFY_REPAIR 租约 + 补丁应用到项目 head
     * （快进守卫：head 已推进返回 409）。响应 {published, projectCommit, sourceRevisionId, message?}。
     */
    @PostMapping("/api/ai-migrations/verifications/{verifyRunId}/publish-fix")
    public ApiResponse<java.util.Map<String, Object>> publishFix(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID verifyRunId,
            HttpServletRequest request
    ) throws java.io.IOException {
        return ApiResponse.ok(
                verifyFixService.publishFix(verifyRunId, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    /**
     * 下载某次构建验证运行的产物（review fix round 2：VERIFY_RESULT/VERIFY_SCAN_RESULT/
     * VERIFY_REPORT 三类；kind 为 verify_result / verify_scan_result / verify_report，
     * 大小写不敏感）。归属校验与详情一致；未知 kind 或产物缺失返回 404。
     */
    @GetMapping("/api/ai-migrations/verifications/{verifyRunId}/artifacts/{kind}/download")
    public ResponseEntity<Resource> downloadVerificationArtifact(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID verifyRunId,
            @PathVariable String kind
    ) {
        AiMigrationService.VerifyArtifactKind artifactKind = AiMigrationService.VerifyArtifactKind.of(kind);
        if (artifactKind == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_ARTIFACT_NOT_FOUND",
                    "构建验证产物类型不存在 / Verification artifact kind not found");
        }
        AiMigrationService.DownloadableArtifact artifact = aiMigrationService.downloadVerificationArtifact(
                verifyRunId, artifactKind, principal.id(), principal.superAdmin());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(artifact.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(artifact.filename())
                        .build()
                        .toString())
                .body(artifact.resource());
    }

    @GetMapping("/api/ai-migrations/{runId}/history")
    public ApiResponse<java.util.List<AiMigrationHistoryService.HistoryResponse>> history(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                historyService.history(runId, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    @GetMapping("/api/ai-migrations/{runId}/repo-file")
    public ApiResponse<String> repoFile(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            @RequestParam String path,
            @RequestParam(required = false) String ref,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                historyService.repoFile(runId, path, ref, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    @PostMapping("/api/ai-migrations/{runId}/rollback")
    public ApiResponse<AiMigrationHistoryService.RollbackResponse> rollback(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            @RequestBody(required = false) AiMigrationHistoryService.RollbackRequest body,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                historyService.rollback(runId, body, principal.id(), principal.superAdmin(),request.getHeader("Idempotency-Key")),
                TraceIdFilter.currentTraceId(request));
    }

    @PostMapping("/api/projects/{projectId}/ai-migrations")
    public ApiResponse<TaskResponse> create(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID projectId,
            @RequestBody(required = false) AiMigrationRequest body,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                aiMigrationService.create(projectId, body, principal.id(), principal.superAdmin(), request),
                TraceIdFilter.currentTraceId(request));
    }

    @GetMapping("/api/projects/{projectId}/ai-migrations")
    public ApiResponse<PageResponse<AiMigrationResponse>> list(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID projectId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                aiMigrationService.list(projectId, page, pageSize, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    @GetMapping("/api/ai-migrations/{runId}")
    public ApiResponse<AiMigrationResponse> detail(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(
                aiMigrationService.detail(runId, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    private AiMigrationService.ArtifactKind requireArtifactKind(String kind) {
        AiMigrationService.ArtifactKind artifactKind = AiMigrationService.ArtifactKind.fromPathValue(kind);
        if (artifactKind == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "AI_MIGRATION_ARTIFACT_KIND_INVALID",
                    "迁移产物类型不正确 / Invalid migration artifact kind");
        }
        return artifactKind;
    }

    /** 读取某次运行的迁移产物文本用于页面内展示；kind 为 diff 或 result。 */
    @GetMapping("/api/ai-migrations/{runId}/artifacts/{kind}")
    public ApiResponse<AiMigrationService.ArtifactContent> artifactContent(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            @PathVariable String kind,
            HttpServletRequest request
    ) {
        Long version=artifactVersion(request);
        return ApiResponse.ok(
                version==null?aiMigrationService.artifactContent(runId, requireArtifactKind(kind), principal.id(),principal.superAdmin())
                    :aiMigrationService.artifactContent(runId,requireArtifactKind(kind),principal.id(),principal.superAdmin(),version),
                TraceIdFilter.currentTraceId(request));
    }

    /** 下载某次运行的迁移产物；kind 为 diff（补丁）或 result（逐条目结论）。 */
    @GetMapping("/api/ai-migrations/{runId}/artifacts/{kind}/download")
    public ResponseEntity<Resource> downloadArtifact(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            @PathVariable String kind,
            HttpServletRequest request
    ) {
        AiMigrationService.ArtifactKind artifactKind = requireArtifactKind(kind);
        Long version=artifactVersion(request);
        AiMigrationService.DownloadableArtifact artifact = version==null?aiMigrationService.downloadArtifact(
                runId, artifactKind, principal.id(), principal.superAdmin()):aiMigrationService.downloadArtifact(runId,artifactKind,principal.id(),principal.superAdmin(),version);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(artifact.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(artifact.filename())
                        .build()
                        .toString())
                .body(artifact.resource());
    }

    private Long artifactVersion(HttpServletRequest request) {
        String value=request.getParameter("artifactVersion");if(value==null)return null;
        try {long version=Long.parseLong(value);if(version<1)throw new NumberFormatException();return version;}
        catch(NumberFormatException invalid) {throw new ApiException(HttpStatus.BAD_REQUEST,"AI_MIGRATION_ARTIFACT_VERSION_INVALID","产物版本必须为正整数 / Artifact version must be a positive integer");}
    }
}
