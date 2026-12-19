package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.rvport.backend.common.web.ApiResponse;
import cn.rvport.backend.common.web.PageResponse;
import cn.rvport.backend.task.TaskResponse;
import cn.rvport.backend.task.TaskStatus;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AiMigrationControllerTests {
    @Test void explicitArtifactVersionIsValidatedAndForwardedForContentAndDownload() {
        var resource=new org.springframework.core.io.ByteArrayResource(new byte[]{1});
        when(service.artifactContent(runId,AiMigrationService.ArtifactKind.DIFF,actor,false,2L)).thenReturn(new AiMigrationService.ArtifactContent("diff","v2.patch","fixed",false));
        when(service.downloadArtifact(runId,AiMigrationService.ArtifactKind.DIFF,actor,false,2L)).thenReturn(new AiMigrationService.DownloadableArtifact("v2.patch","text/x-diff",resource));
        request.setParameter("artifactVersion","2");assertThat(controller.artifactContent(principal,runId,"diff",request).data().content()).isEqualTo("fixed");
        assertThat(controller.downloadArtifact(principal,runId,"diff",request).getBody()).isSameAs(resource);
        for(String invalid:List.of("0","-1","abc","9223372036854775808")) {
            request.setParameter("artifactVersion",invalid);
            assertThatThrownBy(()->controller.artifactContent(principal,runId,"diff",request)).extracting("code").isEqualTo("AI_MIGRATION_ARTIFACT_VERSION_INVALID");
        }
    }

    final AiMigrationService service = mock(AiMigrationService.class);
    final AiMigrationHistoryService historyService = mock(AiMigrationHistoryService.class);
    final AiMigrationController controller = new AiMigrationController(service, historyService,
            mock(AiMigrationVerifyFixService.class),
            org.mockito.Mockito.mock(cn.rvport.backend.ai.migration.AiMigrationOptimizeDiffService.class),
            org.mockito.Mockito.mock(VerifyReportPublisher.class));
    final UUID project = UUID.randomUUID();
    final UUID runId = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();
    final cn.rvport.backend.security.RvPortUserPrincipal principal = new cn.rvport.backend.security.RvPortUserPrincipal(
            actor, "user", "User", "user@example.com", false, false,
            cn.rvport.backend.user.UserStatus.ACTIVE);
    final org.springframework.mock.web.MockHttpServletRequest request =
            new org.springframework.mock.web.MockHttpServletRequest();

    @BeforeEach
    void setup() {
        when(service.create(any(), any(), any(), anyBoolean(), any())).thenReturn(new TaskResponse(UUID.randomUUID(),
                project, "AI_MIGRATION", TaskStatus.PENDING, 0, null, null, null, null, null, null, null, Map.of()));
        when(service.list(any(), anyInt(), anyInt(), any(), anyBoolean()))
                .thenReturn(PageResponse.of(List.of(), 0, 20, 0));
        when(service.detail(any(), any(), anyBoolean())).thenReturn(AiMigrationResponse.from(
                new AiMigrationRunView(runId, project, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                        "SUCCEEDED", Map.of(), 1, 1, 0, 0, UUID.randomUUID(), UUID.randomUUID(), null, null, null),
                List.of()));
    }

    @Test
    void createsEndpointDelegatesToServiceAndReturnsTask() {
        ApiResponse<TaskResponse> response = controller.create(principal, project, new AiMigrationRequest(null), request);
        assertThat(response.data().type()).isEqualTo("AI_MIGRATION");
        verify(service).create(org.mockito.ArgumentMatchers.eq(project), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq(actor), org.mockito.ArgumentMatchers.eq(false), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void listsAndDetailsEndpointsDelegateToService() {
        ApiResponse<PageResponse<AiMigrationResponse>> list = controller.list(principal, project, 0, 20, request);
        assertThat(list.data().items()).isEmpty();

        ApiResponse<AiMigrationResponse> detail = controller.detail(principal, runId, request);
        assertThat(detail.data().status()).isEqualTo("SUCCEEDED");
        assertThat(detail.data().itemCount()).isEqualTo(1);
        verify(service).detail(runId, actor, false);
    }

    @Test
    void downloadEndpointReturnsAttachmentResponse() {
        var resource = new org.springframework.core.io.ByteArrayResource("+line".getBytes());
        when(service.downloadArtifact(org.mockito.ArgumentMatchers.eq(runId),
                org.mockito.ArgumentMatchers.eq(AiMigrationService.ArtifactKind.DIFF),
                org.mockito.ArgumentMatchers.eq(actor), org.mockito.ArgumentMatchers.eq(false)))
                .thenReturn(new AiMigrationService.DownloadableArtifact("migration-diff.patch", "text/x-diff", resource));

        var response = controller.downloadArtifact(principal, runId, "diff", request);

        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(response.getHeaders().getContentType().toString()).isEqualTo("text/x-diff");
        assertThat(response.getHeaders().getFirst(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION))
                .contains("attachment").contains("migration-diff.patch");
        assertThat(response.getBody()).isSameAs(resource);
    }

    @Test
    void artifactContentEndpointDelegatesToServiceAndReturnsText() {
        when(service.artifactContent(runId, AiMigrationService.ArtifactKind.DIFF, actor, false))
                .thenReturn(new AiMigrationService.ArtifactContent("diff", "migration-diff.patch", "+line", false));

        var response = controller.artifactContent(principal, runId, "diff", request);

        assertThat(response.data().content()).isEqualTo("+line");
        assertThat(response.data().truncated()).isFalse();
    }

    @Test
    void artifactContentEndpointRejectsUnknownArtifactKind() {
        assertThatThrownBy(() -> controller.artifactContent(principal, runId, "nope", request))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_ARTIFACT_KIND_INVALID");
    }

    @Test
    void downloadEndpointRejectsUnknownArtifactKind() {
        assertThatThrownBy(() -> controller.downloadArtifact(principal, runId, "nope", request))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_ARTIFACT_KIND_INVALID");
    }

    @Test
    void historyEndpointsDelegateToHistoryService() {
        when(historyService.history(runId, actor, false)).thenReturn(List.of());
        when(historyService.repoFile(org.mockito.ArgumentMatchers.eq(runId),
                org.mockito.ArgumentMatchers.eq("source/src/a.c"), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(actor), org.mockito.ArgumentMatchers.eq(false)))
                .thenReturn("int a;\n");
        when(historyService.rollback(org.mockito.ArgumentMatchers.eq(runId), any(),
                org.mockito.ArgumentMatchers.eq(actor), org.mockito.ArgumentMatchers.eq(false),org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(new AiMigrationHistoryService.RollbackResponse("headhash", List.of()));

        assertThat(controller.history(principal, runId, request).data()).isEmpty();
        assertThat(controller.repoFile(principal, runId, "source/src/a.c", null, request).data()).isEqualTo("int a;\n");
        assertThat(controller.rollback(principal, runId,
                new AiMigrationHistoryService.RollbackRequest("working-tree", null), request).data().head())
                .isEqualTo("headhash");
        verify(historyService).history(runId, actor, false);
        verify(historyService).repoFile(runId, "source/src/a.c", null, actor, false);
        verify(historyService).rollback(runId, new AiMigrationHistoryService.RollbackRequest("working-tree", null), actor, false,null);
    }
}
