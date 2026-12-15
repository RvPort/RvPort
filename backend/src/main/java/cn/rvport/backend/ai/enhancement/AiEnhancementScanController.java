package cn.rvport.backend.ai.enhancement;

import cn.rvport.backend.common.web.ApiResponse;
import cn.rvport.backend.security.RvPortUserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** 独立增强扫描任务 API：发起 / 查询 / 列表。 */
@RestController
@RequestMapping("/api/projects/{projectId}/enhancement-scans")
public class AiEnhancementScanController {

    private final AiEnhancementScanService service;

    public AiEnhancementScanController(AiEnhancementScanService service) {
        this.service = service;
    }

    public record CreateRequest(UUID scanRunId) {}

    @PostMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(@PathVariable UUID projectId,
            @RequestBody CreateRequest body, @RequestHeader("Idempotency-Key") String key,
            @AuthenticationPrincipal RvPortUserPrincipal user, HttpServletRequest request) {
        return ResponseEntity.ok().body(ApiResponse.ok(service.create(projectId, body.scanRunId(), user.id()),
                cn.rvport.backend.common.web.TraceIdFilter.currentTraceId(request)));
    }

    @GetMapping("/{runId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> detail(@PathVariable UUID projectId,
            @PathVariable UUID runId, @AuthenticationPrincipal RvPortUserPrincipal user, HttpServletRequest request) {
        return ResponseEntity.ok().body(ApiResponse.ok(service.detail(projectId, runId, user.id(), user.superAdmin()),
                cn.rvport.backend.common.web.TraceIdFilter.currentTraceId(request)));
    }
}
