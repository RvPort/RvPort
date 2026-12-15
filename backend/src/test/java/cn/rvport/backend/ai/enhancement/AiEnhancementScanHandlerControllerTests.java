package cn.rvport.backend.ai.enhancement;

import cn.rvport.backend.common.web.ApiResponse;
import cn.rvport.backend.security.RvPortUserPrincipal;
import cn.rvport.backend.task.RvPortTaskTypes;
import cn.rvport.backend.user.UserStatus;
import cn.rvport.backend.worker.TaskExecutionContext;
import cn.rvport.backend.worker.TaskHandlerResult;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AiEnhancementScanHandlerControllerTests {

    final AiEnhancementScanService service = mock(AiEnhancementScanService.class);
    final AiEnhancementScanController controller = new AiEnhancementScanController(service);
    final UUID projectId = UUID.randomUUID();
    final UUID scanRunId = UUID.randomUUID();
    final UUID runId = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();
    final RvPortUserPrincipal principal = new RvPortUserPrincipal(
            actor, "user", "User", "user@example.com", false, false, UserStatus.ACTIVE);
    final MockHttpServletRequest request = new MockHttpServletRequest();

    @Test
    void handlerDeclaresTaskTypeAndWrapsCheckedFailures() throws Exception {
        var handler = new AiEnhancementScanHandler(service);
        assertThat(handler.taskType()).isEqualTo(RvPortTaskTypes.AI_ENHANCE_SCAN);
        var context = mock(TaskExecutionContext.class);
        when(context.input(AiEnhancementScanInput.class)).thenReturn(new AiEnhancementScanInput(
                projectId, runId, scanRunId, null));
        when(service.execute(any(), any())).thenThrow(new java.io.IOException("AI_ENHANCE_SCAN_OUTPUT_MISSING"));
        assertThatThrownBy(() -> handler.handle(context))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AI_ENHANCE_SCAN_OUTPUT_MISSING");
        doReturn(3).when(service).execute(any(), any()); // when() 会触发已挂的 thenThrow，用 doReturn 安全重挂
        assertThat(handler.handle(context).message()).contains("3");
    }

    @Test
    void createEndpointDelegatesAndReturnsEnvelope() {
        var created = Map.of("taskId", UUID.randomUUID(), "runId", runId);
        when(service.create(projectId, scanRunId, actor)).thenReturn(Map.<String, Object>copyOf(created));
        var request2 = new MockHttpServletRequest();
        var response = controller.create(projectId, new AiEnhancementScanController.CreateRequest(scanRunId),
                "k", principal, request2);
        assertThat(response.getBody().data()).containsEntry("runId", runId);
        verify(service).create(projectId, scanRunId, actor);
    }

    @Test
    void detailEndpointDelegatesAndReturnsEnvelope() {
        var run = Map.<String, Object>of("id", runId, "status", "PENDING");
        when(service.detail(projectId, runId, actor, false)).thenReturn(Map.<String, Object>copyOf(run));
        var response = controller.detail(projectId, runId, principal, request);
        assertThat(response.getBody().data()).containsEntry("status", "PENDING");
        verify(service).detail(projectId, runId, actor, false);
    }

    @Test
    void handlerRestoresInterruptFlagOnInterruption() throws Exception {
        var handler = new AiEnhancementScanHandler(service);
        var context = mock(TaskExecutionContext.class);
        when(context.input(AiEnhancementScanInput.class)).thenReturn(new AiEnhancementScanInput(
                projectId, runId, scanRunId, null));
        when(service.execute(any(), any())).thenThrow(new InterruptedException("interrupted"));
        assertThatThrownBy(() -> handler.handle(context))
                .isInstanceOf(IllegalStateException.class);
        assertThat(java.lang.Thread.interrupted()).isTrue(); // 中断标志被恢复
    }
}
