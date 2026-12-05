package cn.rvport.backend.ai.migration;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.common.web.ApiResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import cn.rvport.backend.common.web.TraceIdFilter;
import cn.rvport.backend.ai.migration.AiMigrationHistoryService.HistoryResponse;
import cn.rvport.backend.security.RvPortUserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 编辑修复结果（Web IDE）：迁移运行仓库的人工编辑端点。
 *
 * <p>契约由前端 PR#34 定义（view=editor 的 Web IDE）。运行中的迁移禁止写入
 * （AI_MIGRATION_MIGRATION_ACTIVE），乐观锁以 HEAD==baseCommit 校验。
 */
@RestController
public class AiMigrationEditorController {

    private final AiMigrationHistoryService historyService;
    private final AiMigrationRepository repository;

    public AiMigrationEditorController(AiMigrationHistoryService historyService,
            AiMigrationRepository repository) {
        this.historyService = historyService;
        this.repository = repository;
    }

    /** 编辑工作区：AI 提交、当前 HEAD、可编辑文件清单。 */
    @GetMapping("/api/ai-migrations/{runId}/editor")
    public ApiResponse<Map<String, Object>> workspace(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            HttpServletRequest request
    ) throws java.io.IOException, InterruptedException {
        return ApiResponse.ok(
                historyService.editorWorkspace(runId, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    /** 读取指定版本的文件内容。 */
    @GetMapping("/api/ai-migrations/{runId}/editor/file")
    public ApiResponse<String> file(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            @RequestParam String ref,
            @RequestParam String path,
            HttpServletRequest request
    ) throws java.io.IOException, InterruptedException {
        return ApiResponse.ok(
                historyService.editorFile(runId, principal.id(), principal.superAdmin(), ref, path),
                TraceIdFilter.currentTraceId(request));
    }

    /** 保存人工编辑（乐观锁 + manual 提交）。 */
    @PostMapping("/api/ai-migrations/{runId}/editor/commits")
    public ApiResponse<Map<String, String>> save(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            @RequestBody SaveEditsRequest body,
            HttpServletRequest request
    ) throws java.io.IOException, InterruptedException {
        requireRunIdle(runId);
        return ApiResponse.ok(
                historyService.saveEdits(runId, principal.id(), principal.superAdmin(),
                        body.baseCommit(), body.changes()),
                TraceIdFilter.currentTraceId(request));
    }

    /** 编辑提交历史（manual 类型）。 */
    @GetMapping("/api/ai-migrations/{runId}/editor/commits")
    public ApiResponse<List<AiMigrationHistoryService.HistoryResponse>> commitHistory(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            HttpServletRequest request
    ) throws java.io.IOException, InterruptedException {
        return ApiResponse.ok(
                historyService.editorCommitHistory(runId, principal.id(), principal.superAdmin()),
                TraceIdFilter.currentTraceId(request));
    }

    /** 编辑提交的补丁下载。 */
    @GetMapping("/api/ai-migrations/{runId}/editor/commits/{commit}/patch")
    public org.springframework.http.ResponseEntity<byte[]> patch(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID runId,
            @PathVariable String commit,
            @RequestParam(required = false) String download,
            HttpServletRequest request
    ) throws java.io.IOException, InterruptedException {
        historyService.locateForEditor(runId, principal.id(), principal.superAdmin());
        String patch = historyService.editorPatch(runId, principal.id(), principal.superAdmin(), commit);
        byte[] bytes = patch.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.parseMediaType("text/plain; charset=utf-8"));
        if (download != null) {
            headers.setContentDisposition(org.springframework.http.ContentDisposition.attachment()
                    .filename("editor-" + commit + ".patch", java.nio.charset.StandardCharsets.UTF_8).build());
        }
        return new org.springframework.http.ResponseEntity<>(bytes, headers, org.springframework.http.HttpStatus.OK);
    }

    /** 运行中的迁移禁止人工写入（spec：执行中的源码与人工调整互斥）。 */
    private void requireRunIdle(UUID runId) {
        var run = repository.findRun(runId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                        "迁移运行不存在 / Migration run not found"));
        if ("PENDING".equals(run.status()) || "RUNNING".equals(run.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "AI_MIGRATION_MIGRATION_ACTIVE",
                    "迁移执行中，禁止人工编辑 / Migration in progress; editing disabled");
        }
    }

    /** 保存请求体。 */
    public record SaveEditsRequest(String baseCommit, List<Map<String, String>> changes) {
    }
}
