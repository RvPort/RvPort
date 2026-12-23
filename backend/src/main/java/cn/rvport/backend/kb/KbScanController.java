package cn.rvport.backend.kb;

import cn.rvport.backend.common.web.ApiResponse;
import cn.rvport.backend.common.web.PageResponse;
import cn.rvport.backend.common.web.TraceIdFilter;
import cn.rvport.backend.security.RvPortUserPrincipal;
import cn.rvport.backend.task.TaskResponse;
import cn.rvport.backend.workflow.DomainLatestResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

@RestController
@Validated
public class KbScanController {

    private final KbScanService kbScanService;
    private final cn.rvport.backend.source.baseline.SourceAnalysisFacts sourceFacts;

    public KbScanController(KbScanService kbScanService) {
        this(kbScanService,null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public KbScanController(KbScanService kbScanService,cn.rvport.backend.source.baseline.SourceAnalysisFacts sourceFacts) {
        this.kbScanService = kbScanService;this.sourceFacts=sourceFacts;
    }

    @PostMapping("/api/projects/{projectId}/kb-scans")
    public ApiResponse<TaskResponse> create(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID projectId,
            @RequestBody(required = false) KbScanRequest body,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(kbScanService.create(projectId, body, principal.id(), principal.superAdmin(), request), TraceIdFilter.currentTraceId(request));
    }

    @GetMapping("/api/projects/{projectId}/kb-scans")
    public ApiResponse<PageResponse<KbScanResponse>> list(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID projectId,
            @Valid @ModelAttribute KbScanListRequest query,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(kbScanService.list(projectId, query, principal.id(), principal.superAdmin()), TraceIdFilter.currentTraceId(request));
    }

    @GetMapping("/api/projects/{projectId}/kb-scans/latest")
    public ApiResponse<DomainLatestResponse<KbScanResponse>> latest(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID projectId,
            HttpServletRequest request
    ) {
        var result=kbScanService.latest(projectId, principal.id(), principal.superAdmin());
        return ApiResponse.ok(sourceFacts==null?result:sourceFacts.latest(result,projectId,principal.id()), TraceIdFilter.currentTraceId(request));
    }

    @GetMapping("/api/kb-scans/{scanId}")
    public ApiResponse<KbScanResponse> get(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID scanId,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(kbScanService.get(scanId, principal.id(), principal.superAdmin()), TraceIdFilter.currentTraceId(request));
    }

    @GetMapping("/api/kb-scans/{scanId}/findings")
    public ApiResponse<PageResponse<FindingResponse>> findings(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID scanId,
            @Valid @ModelAttribute FindingListRequest query,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(kbScanService.findings(scanId, query, principal.id(), principal.superAdmin()), TraceIdFilter.currentTraceId(request));
    }

    @GetMapping("/api/kb-scans/{scanId}/artifacts")
    public ApiResponse<PageResponse<KbScanArtifactSummaryResponse>> artifacts(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID scanId,
            @Valid @ModelAttribute KbScanArtifactListRequest query,
            HttpServletRequest request
    ) {
        return ApiResponse.ok(kbScanService.artifacts(scanId, query, principal.id(), principal.superAdmin()), TraceIdFilter.currentTraceId(request));
    }

    @GetMapping("/api/kb-scans/{scanId}/artifacts/{artifactId}/download")
    public ResponseEntity<Resource> downloadArtifact(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID scanId,
            @PathVariable UUID artifactId
    ) {
        KbScanService.DownloadableKbScanArtifact artifact = kbScanService.downloadArtifact(scanId, artifactId, principal.id(), principal.superAdmin());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(artifact.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(artifact.filename())
                        .build()
                .toString())
                .body(artifact.resource());
    }

    @GetMapping("/api/kb-scans/{scanId}/artifacts:download")
    public ResponseEntity<Resource> downloadArtifactByFormat(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID scanId,
            @RequestParam String format
    ) {
        KbScanService.DownloadableKbScanArtifact artifact = kbScanService.downloadArtifactByFormat(scanId, format, principal.id(), principal.superAdmin());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(artifact.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(artifact.filename())
                        .build()
                        .toString())
                .body(artifact.resource());
    }

    @GetMapping("/api/findings/{findingId}")
    public ApiResponse<FindingResponse> finding(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID findingId,
            HttpServletRequest request
    ) {
        String detail=request.getParameter("detail");
        return ApiResponse.ok(detail==null?kbScanService.finding(findingId, principal.id(), principal.superAdmin()):
                kbScanService.finding(findingId,principal.id(),principal.superAdmin(),detail),TraceIdFilter.currentTraceId(request));
    }

    @GetMapping({"/api/findings/{findingId}/occurrences","/api/findings/{findingId}/evidence"})
    public ApiResponse<PageResponse<java.util.Map<String,Object>>> evidence(
            @AuthenticationPrincipal RvPortUserPrincipal principal,@PathVariable UUID findingId,
            @RequestParam(defaultValue="1") String page,@RequestParam(defaultValue="20") String pageSize,
            @RequestParam(defaultValue="STEPS") String section,@RequestParam(required=false) String ownerType,
            @RequestParam(required=false) String ownerId,HttpServletRequest request) {
        boolean locations=request.getRequestURI().endsWith("/occurrences");
        try {
            if (!locations && "OCCURRENCES".equals(section)) throw new NumberFormatException();
            return ApiResponse.ok(kbScanService.evidence(findingId,principal.id(),principal.superAdmin(),
                    locations?"OCCURRENCES":section,ownerType,ownerId,Integer.parseInt(page),Integer.parseInt(pageSize)),
                    TraceIdFilter.currentTraceId(request));
        } catch (NumberFormatException invalid) {
            throw new cn.rvport.backend.common.error.ApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "FINDING_QUERY_INVALID","分页或证据分区无效 / Invalid page or evidence section");
        }
    }

    @GetMapping("/api/findings/{findingId}/code-context")
    public ApiResponse<FindingCodeContextResponse> codeContext(
            @AuthenticationPrincipal RvPortUserPrincipal principal,
            @PathVariable UUID findingId,
            HttpServletRequest request
    ) {
        var params=request.getParameterMap();
        if (params.isEmpty()) {
            return ApiResponse.ok(kbScanService.codeContext(findingId, principal.id(), principal.superAdmin()), TraceIdFilter.currentTraceId(request));
        }
        if (params.size()!=1 || params.values().iterator().next().length!=1 ||
                !(params.containsKey("stepId") || params.containsKey("occurrenceId"))) {
            throw new cn.rvport.backend.common.error.ApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "FINDING_QUERY_INVALID","选择参数无效 / Invalid location selector");
        }
        return ApiResponse.ok(kbScanService.codeContext(findingId,principal.id(),principal.superAdmin(),
                params.keySet().iterator().next(),params.values().iterator().next()[0]),TraceIdFilter.currentTraceId(request));
    }
}
