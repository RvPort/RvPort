package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.rvport.backend.artifact.StoredArtifactOwnerType;
import cn.rvport.backend.artifact.StoredArtifactView;
import cn.rvport.backend.common.web.ApiResponse;
import cn.rvport.backend.security.PasswordChangeRequiredFilter;
import cn.rvport.backend.security.RvPortUserPrincipal;
import cn.rvport.backend.security.SecurityErrorWriter;
import cn.rvport.backend.task.TaskResponse;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.user.UserStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * 构建验证三端点（计划 Task 5）：POST 发起返回 TaskResponse、GET 列表与详情返回
 * AiMigrationVerifyResponse；未认证 401；跨项目迁移 run 归属校验 404（Service 层）。
 */
class AiMigrationVerificationControllerTests {

    // ---------- Controller 委托（直调形态，照 AiMigrationControllerTests） ----------

    final AiMigrationService service = mock(AiMigrationService.class);
    final AiMigrationHistoryService historyService = mock(AiMigrationHistoryService.class);
    final AiMigrationController controller = new AiMigrationController(service, historyService,
            mock(AiMigrationVerifyFixService.class),
            org.mockito.Mockito.mock(cn.rvport.backend.ai.migration.AiMigrationOptimizeDiffService.class),
            org.mockito.Mockito.mock(VerifyReportPublisher.class));
    final UUID projectId = UUID.randomUUID();
    final UUID migrationRunId = UUID.randomUUID();
    final UUID verifyRunId = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();
    final RvPortUserPrincipal principal = new RvPortUserPrincipal(
            actor, "user", "User", "user@example.com", false, false, UserStatus.ACTIVE);
    final MockHttpServletRequest request = new MockHttpServletRequest();

    private AiMigrationVerifyRunView verifyRun(String status) {
        return new AiMigrationVerifyRunView(verifyRunId, projectId, UUID.randomUUID(), migrationRunId, status,
                Map.of("verifyStatus", "PASS"), OffsetDateTime.now(), OffsetDateTime.now(), null);
    }

    private StoredArtifactView artifact(String type) {
        return new StoredArtifactView(UUID.randomUUID(), projectId, UUID.randomUUID(),
                StoredArtifactOwnerType.AI_MIGRATION, verifyRunId, type, "bucket", "object",
                "application/json", 16, "sha256", Map.of(), OffsetDateTime.now());
    }

    @Test
    void createVerificationEndpointDelegatesToServiceAndReturnsTask() {
        TaskResponse task = new TaskResponse(UUID.randomUUID(), projectId, "AI_MIGRATION_VERIFY",
                TaskStatus.PENDING, 0, null, null, null, null, null, null, null, Map.of());
        when(service.createVerification(projectId, migrationRunId, actor, false, request)).thenReturn(task);

        ApiResponse<TaskResponse> response = controller.createVerification(principal, projectId, migrationRunId,
                request);

        assertThat(response.data().type()).isEqualTo("AI_MIGRATION_VERIFY");
        assertThat(response.data().status()).isEqualTo(TaskStatus.PENDING);
        verify(service).createVerification(eq(projectId), eq(migrationRunId), eq(actor), eq(false), eq(request));
    }

    @Test
    void listVerificationsEndpointDelegatesToServiceAndReturnsResponses() {
        when(service.listVerifications(projectId, migrationRunId, actor, false))
                .thenReturn(List.of(AiMigrationVerifyResponse.from(verifyRun("SUCCEEDED"),
                        List.of(artifact("VERIFY_RESULT_V1")))));

        ApiResponse<java.util.List<AiMigrationVerifyResponse>> response =
                controller.listVerifications(principal, projectId, migrationRunId, request);

        assertThat(response.data()).hasSize(1);
        assertThat(response.data().get(0).id()).isEqualTo(verifyRunId);
        assertThat(response.data().get(0).status()).isEqualTo("SUCCEEDED");
        assertThat(response.data().get(0).artifacts()).extracting(StoredArtifactView::artifactType)
                .containsExactly("VERIFY_RESULT_V1");
        verify(service).listVerifications(projectId, migrationRunId, actor, false);
    }

    @Test
    void verificationDetailEndpointDelegatesToService() {
        when(service.getVerification(verifyRunId, actor, false))
                .thenReturn(AiMigrationVerifyResponse.from(verifyRun("FAILED"), List.of()));

        ApiResponse<AiMigrationVerifyResponse> response =
                controller.verificationDetail(principal, verifyRunId, request);

        assertThat(response.data().status()).isEqualTo("FAILED");
        assertThat(response.data().artifacts()).isEmpty();
        verify(service).getVerification(verifyRunId, actor, false);
    }

    @Test
    void fixDiffEndpointDelegatesToFixService() {
        // 直接构造的 fixService mock（类字段 mock 的是 Controller 的其余依赖）
        var fixService = mock(AiMigrationVerifyFixService.class);
        var fixController = new AiMigrationController(service, historyService, fixService, org.mockito.Mockito.mock(cn.rvport.backend.ai.migration.AiMigrationOptimizeDiffService.class),
                    org.mockito.Mockito.mock(VerifyReportPublisher.class));
        when(fixService.fixDiff(verifyRunId, actor, false))
                .thenReturn(new AiMigrationVerifyFixService.FixDiffView(true, "base", "head", "FAIL: x",
                        List.of("source.c"), "diff --git a/source.c b/source.c"));

        ApiResponse<AiMigrationVerifyFixService.FixDiffView> response =
                fixController.fixDiff(principal, verifyRunId, request);

        assertThat(response.data().hasFixes()).isTrue();
        assertThat(response.data().baseRef()).isEqualTo("base");
        assertThat(response.data().files()).containsExactly("source.c");
        verify(fixService).fixDiff(verifyRunId, actor, false);
    }

    @Test
    void publishFixEndpointDelegatesToFixServiceAndReturnsPublishResult() throws Exception {
        var fixService = mock(AiMigrationVerifyFixService.class);
        var fixController = new AiMigrationController(service, historyService, fixService, org.mockito.Mockito.mock(cn.rvport.backend.ai.migration.AiMigrationOptimizeDiffService.class),
                    org.mockito.Mockito.mock(VerifyReportPublisher.class));
        when(fixService.publishFix(verifyRunId, actor, false)).thenReturn(Map.of(
                "published", Boolean.TRUE, "projectCommit", "c".repeat(40),
                "sourceRevisionId", UUID.randomUUID().toString()));

        ApiResponse<Map<String, Object>> response = fixController.publishFix(principal, verifyRunId, request);

        assertThat(response.data().get("published")).isEqualTo(Boolean.TRUE);
        assertThat(response.data().get("projectCommit")).isEqualTo("c".repeat(40));
        verify(fixService).publishFix(verifyRunId, actor, false);
    }

    // ---------- 下载端点（review fix round 2：VERIFY_* 三类产物可下载） ----------

    @Test
    void downloadVerificationArtifactDelegatesAndReturnsAttachment() {
        var resource = new org.springframework.core.io.ByteArrayResource("{\"status\":\"PASS\"}".getBytes());
        when(service.downloadVerificationArtifact(verifyRunId,
                AiMigrationService.VerifyArtifactKind.VERIFY_RESULT, actor, false))
                .thenReturn(new AiMigrationService.DownloadableArtifact(
                        "verify-result.json", "application/json", resource));

        var response = controller.downloadVerificationArtifact(principal, verifyRunId, "verify_result");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isSameAs(resource);
        assertThat(response.getHeaders().getFirst("Content-Type")).contains("application/json");
        assertThat(response.getHeaders().getFirst("Content-Disposition")).contains("verify-result.json");
        verify(service).downloadVerificationArtifact(verifyRunId,
                AiMigrationService.VerifyArtifactKind.VERIFY_RESULT, actor, false);
    }

    @Test
    void downloadVerificationArtifactAcceptsEachKindCaseInsensitively() {
        var resource = new org.springframework.core.io.ByteArrayResource(new byte[]{1, 2});
        when(service.downloadVerificationArtifact(eq(verifyRunId), any(
                AiMigrationService.VerifyArtifactKind.class), eq(actor), anyBoolean()))
                .thenReturn(new AiMigrationService.DownloadableArtifact(
                        "verify-report.tar.gz", "application/gzip", resource));

        assertThat(controller.downloadVerificationArtifact(principal, verifyRunId, "VERIFY_REPORT")
                .getStatusCode().value()).isEqualTo(200);
        assertThat(controller.downloadVerificationArtifact(principal, verifyRunId, "verify_scan_result")
                .getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void downloadVerificationArtifactRejectsUnknownKindWithNotFound() {
        // 未知 kind 不触达 Service：路由层直接 404（AI_MIGRATION_ARTIFACT_NOT_FOUND）
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> controller.downloadVerificationArtifact(principal, verifyRunId, "diff"))
                .isInstanceOf(cn.rvport.backend.common.error.ApiException.class)
                .extracting("code").isEqualTo("AI_MIGRATION_ARTIFACT_NOT_FOUND");
        verify(service, org.mockito.Mockito.never()).downloadVerificationArtifact(
                org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.any(AiMigrationService.VerifyArtifactKind.class),
                org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.anyBoolean());
    }

    // ---------- 安全形状（MockMvc + springSecurity，照 ProjectControllerSecurityTests） ----------

    @Test
    void unauthenticatedRequestToVerificationEndpointsIsUnauthorized() throws Exception {
        withMockMvc(mockMvc -> {
            MvcResult create = mockMvc.perform(MockMvcRequestBuilders.post(
                            "/api/projects/" + projectId + "/ai-migrations/" + migrationRunId + "/verification"))
                    .andReturn();
            MvcResult list = mockMvc.perform(MockMvcRequestBuilders.get(
                            "/api/projects/" + projectId + "/ai-migrations/" + migrationRunId + "/verifications"))
                    .andReturn();
            MvcResult detail = mockMvc.perform(MockMvcRequestBuilders.get(
                            "/api/ai-migrations/verifications/" + verifyRunId))
                    .andReturn();
            for (MvcResult result : List.of(create, list, detail)) {
                assertThat(result.getResponse().getStatus()).isEqualTo(401);
                assertThat(result.getResponse().getContentAsString()).contains("AUTH_REQUIRED");
            }
        });
    }

    @Test
    void authenticatedRequestReachesControllerAndReturnsOk() throws Exception {
        withMockMvc(mockMvc -> {
            var auth = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.authorities());
            MvcResult detail = mockMvc.perform(MockMvcRequestBuilders.get(
                            "/api/ai-migrations/verifications/" + verifyRunId)
                            .with(SecurityMockMvcRequestPostProcessors.authentication(auth)))
                    .andReturn();
            assertThat(detail.getResponse().getStatus()).isEqualTo(200);
            assertThat(detail.getResponse().getContentAsString()).contains("\"id\":\"" + verifyRunId);
        });
    }

    private void withMockMvc(MockMvcAction action) throws Exception {
        SecurityContextHolder.clearContext();
        org.springframework.security.test.context.TestSecurityContextHolder.clearContext();
        AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(TestSecurityConfig.class);
        context.refresh();
        try {
            MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context)
                    .apply(SecurityMockMvcConfigurers.springSecurity())
                    .build();
            action.run(mockMvc);
        } finally {
            SecurityContextHolder.clearContext();
            org.springframework.security.test.context.TestSecurityContextHolder.clearContext();
            context.close();
        }
    }

    @FunctionalInterface
    private interface MockMvcAction {
        void run(MockMvc mockMvc) throws Exception;
    }

    @Configuration
    @EnableWebSecurity
    @EnableWebMvc
    static class TestSecurityConfig {

        @Bean
        AiMigrationController aiMigrationController(AiMigrationService aiMigrationService) {
            return new AiMigrationController(aiMigrationService, mock(AiMigrationHistoryService.class),
                    mock(AiMigrationVerifyFixService.class),
                    org.mockito.Mockito.mock(cn.rvport.backend.ai.migration.AiMigrationOptimizeDiffService.class),
                    org.mockito.Mockito.mock(VerifyReportPublisher.class));
        }

        @Bean
        AiMigrationService aiMigrationService() {
            AiMigrationService service = mock(AiMigrationService.class);
            when(service.getVerification(any(), any(), anyBoolean()))
                    .thenAnswer(invocation -> AiMigrationVerifyResponse.from(
                            new AiMigrationVerifyRunView(invocation.getArgument(0), UUID.randomUUID(),
                                    UUID.randomUUID(), UUID.randomUUID(), "SUCCEEDED", Map.of(),
                                    OffsetDateTime.now(), null, null),
                            List.of()));
            return service;
        }

        @Bean
        SecurityErrorWriter securityErrorWriter() {
            return new SecurityErrorWriter(new ObjectMapper().registerModule(new JavaTimeModule()));
        }

        @Bean
        SecurityFilterChain securityFilterChain(HttpSecurity http, SecurityErrorWriter securityErrorWriter)
                throws Exception {
            return http
                    .csrf(csrf -> csrf.disable())
                    .authorizeHttpRequests(authorize -> authorize.anyRequest().authenticated())
                    .exceptionHandling(exceptions -> exceptions
                            .authenticationEntryPoint((req, response, authException) -> securityErrorWriter.write(
                                    req,
                                    response,
                                    HttpStatus.UNAUTHORIZED,
                                    "AUTH_REQUIRED",
                                    "需要登录"
                            ))
                            .accessDeniedHandler((req, response, accessDeniedException) -> securityErrorWriter.write(
                                    req,
                                    response,
                                    HttpStatus.FORBIDDEN,
                                    "FORBIDDEN",
                                    "没有权限执行该操作"
                            )))
                    .addFilterAfter(new PasswordChangeRequiredFilter(securityErrorWriter),
                            SecurityContextHolderFilter.class)
                    .build();
        }
    }
}
