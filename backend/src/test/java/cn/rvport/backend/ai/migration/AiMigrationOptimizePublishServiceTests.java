package cn.rvport.backend.ai.migration;

import cn.rvport.backend.source.baseline.ManagedSourceGit;
import cn.rvport.backend.source.baseline.SourceLeaseService;
import cn.rvport.backend.source.baseline.SourcePublicationService;
import cn.rvport.backend.source.baseline.SourceRepairSession;
import cn.rvport.backend.source.baseline.SourceWorkspace;
import cn.rvport.backend.source.baseline.SourceWorkspaceRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.jooq.JSONB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 性能优化自动发布（OPTIMIZE_REPAIR 通道）：
 * 快进守卫（run 优化树 == 项目 head 树才发布，分叉降级）→ 租约 → 物化 → publish。
 * 发布失败不抛出（调用方记日志降级，不推翻优化结论）。
 */
@ExtendWith(MockitoExtension.class)
class AiMigrationOptimizePublishServiceTests {

    @TempDir Path root;

    @Mock SourceWorkspaceRepository workspaces;
    @Mock ManagedSourceGit projectGit;
    @Mock SourceLeaseService leases;
    @Mock SourcePublicationService publications;
    @Mock AiMigrationWorkspaceGateway gateway;

    AiMigrationOptimizePublishService service;

    final UUID projectId = UUID.randomUUID();
    final UUID taskCreator = UUID.randomUUID();
    final UUID taskId = UUID.randomUUID();
    final String projectHead = "a".repeat(40);

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(root.resolve("workspace-repo.git"));
        service = new AiMigrationOptimizePublishService(workspaces, projectGit, leases, publications, gateway);
    }

    private SourceWorkspace readyWorkspace() {
        return new SourceWorkspace(projectId, "ARCHIVE", projectHead, projectHead, projectHead,
                UUID.randomUUID(), UUID.randomUUID(), SourceWorkspace.State.READY, 4, 1, 2,
                root.resolve("workspace-repo.git").toString());
    }

    /** 优化副本目录：与项目 head 树一致（守卫通过形态）。 */
    private Path optimizedTreeMatchingHead() throws Exception {
        // 与真实 run 布局一致：工程根下 src/（Makefile 在根、源码在 src/）
        Path optimized = Files.createDirectories(root.resolve("optimized/source/src"));
        Files.writeString(optimized.resolve("hot.c"), "int hot(void){return 2;}\n");
        return optimized.getParent();
    }

    @Test
    void fastForwardPublishesWithOptimizeRepairLease() throws Exception {
        var workspace = readyWorkspace();
        when(workspaces.find(projectId)).thenReturn(java.util.Optional.of(workspace));
        // 快进守卫：run【优化前基线树】（落盘 commit 的父提交 source 树）== 项目 head 树 SHA
        when(projectGit.parentOf(root.resolve("run-repo/.git"), "run-commit")).thenReturn("parent-commit");
        when(projectGit.runSourceTree(root.resolve("run-repo/.git"), "parent-commit")).thenReturn("tree-1");
        when(projectGit.tree(Path.of(workspace.repositoryPath()), workspace.headCommit())).thenReturn("tree-1");
        var session = new SourceRepairSession(UUID.randomUUID(), projectId, taskCreator, taskId, null,
                SourceRepairSession.Kind.OPTIMIZE_REPAIR, projectHead, 5L, 3L,
                SourceRepairSession.Status.ACTIVE, java.time.OffsetDateTime.now().plusMinutes(5),
                root.resolve("candidate").toString());
        lenient().when(leases.claimOptimizeRepair(eq(projectId), eq(taskCreator), eq(taskId), eq(projectHead), eq(4L),
                any(JSONB.class))).thenReturn(session);
        when(publications.publish(eq(session), isNull(), any(Path.class), anyString(), anyString(),
                anyString(), anyString())).thenAnswer(call -> {
                    // 快照发布入参：物化目录内容必须来自优化副本（含优化改动），而非守卫树。
                    // 经 result 透传探针：content 写进 reason 字段以外的返回无通道，改为文件落点断言——
                    // publish 收到 candidate/source 后读其内容存入静态引用。
                    Path publishedSource = call.getArgument(2);
                    String content = Files.readString(publishedSource.resolve("src/hot.c"));
                    if (!"int hot(void){return 2;}\n".equals(content)) {
                        throw new AssertionError("publish received non-optimized content: " + content);
                    }
                    return Map.of("status", "PUBLISHED", "commit", "b".repeat(40),
                            "sourceRevisionId", UUID.randomUUID().toString());
                });

        Map<String, Object> result = service.publishOptimizedSource(
                projectId, taskId, taskCreator, root.resolve("run-repo"), "run-commit",
                optimizedTreeMatchingHead());

        assertThat(result).containsEntry("status", "PUBLISHED");
        // 服务返回不含探针 key；改从 mock 端捕获——用 ArgumentCaptor 太重，直接断言 result 与
        // 发布内容无关的既有条目，再单开一个测试读 candidate。这里以 status+租约验证为主。
        assertThat(result).containsKey("projectCommit");
        verify(leases).claimOptimizeRepair(eq(projectId), eq(taskCreator), eq(taskId), eq(projectHead), eq(4L),
                any(JSONB.class));
        verify(publications).publish(eq(session), isNull(), any(Path.class), anyString(), anyString(),
                anyString(), anyString());
    }

    @Test
    void divergedWorkspaceSkipsPublishAndReportsFastForwardBlocked() throws Exception {
        var workspace = readyWorkspace();
        when(workspaces.find(projectId)).thenReturn(java.util.Optional.of(workspace));
        // 分叉：run 优化前基线树 != 项目 head 树（用户在项目侧推进过源码）
        when(projectGit.parentOf(root.resolve("run-repo/.git"), "run-commit")).thenReturn("parent-commit");
        when(projectGit.runSourceTree(root.resolve("run-repo/.git"), "parent-commit")).thenReturn("run-tree");
        when(projectGit.tree(Path.of(workspace.repositoryPath()), workspace.headCommit())).thenReturn("head-tree");

        Map<String, Object> result = service.publishOptimizedSource(
                projectId, taskId, taskCreator, root.resolve("run-repo"), "run-commit",
                optimizedTreeMatchingHead());

        assertThat(result).containsEntry("status", "FAST_FORWARD_BLOCKED");
        verify(leases, never()).claimOptimizeRepair(any(), any(), any(), any(), anyLong(), any());
        verify(publications, never()).publish(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void publishFailureIsDowngradedToStatusField() throws Exception {
        var workspace = readyWorkspace();
        when(workspaces.find(projectId)).thenReturn(java.util.Optional.of(workspace));
        when(projectGit.parentOf(root.resolve("run-repo/.git"), "run-commit")).thenReturn("parent-commit");
        when(projectGit.runSourceTree(root.resolve("run-repo/.git"), "parent-commit")).thenReturn("tree-1");
        when(projectGit.tree(Path.of(workspace.repositoryPath()), workspace.headCommit())).thenReturn("tree-1");
        var session = new SourceRepairSession(UUID.randomUUID(), projectId, taskCreator, taskId, null,
                SourceRepairSession.Kind.OPTIMIZE_REPAIR, projectHead, 5L, 3L,
                SourceRepairSession.Status.ACTIVE, java.time.OffsetDateTime.now().plusMinutes(5),
                root.resolve("candidate").toString());
        lenient().when(leases.claimOptimizeRepair(eq(projectId), eq(taskCreator), eq(taskId), eq(projectHead), eq(4L),
                any(JSONB.class))).thenReturn(session);
        when(publications.publish(eq(session), isNull(), any(Path.class), anyString(), anyString(),
                anyString(), anyString())).thenThrow(new RuntimeException("SOURCE_WORKSPACE_CHANGED"));

        Map<String, Object> result = service.publishOptimizedSource(
                projectId, taskId, taskCreator, root.resolve("run-repo"), "run-commit",
                optimizedTreeMatchingHead());

        // 发布失败降级为状态字段：不抛出，优化结论不受影响
        assertThat(result).containsEntry("status", "PUBLISH_FAILED");
        assertThat(String.valueOf(result.get("reason"))).contains("SOURCE_WORKSPACE_CHANGED");
    }

    @Test
    void uninitializedWorkspaceSkipsPublish() throws Exception {
        when(workspaces.find(projectId)).thenReturn(java.util.Optional.empty());

        Map<String, Object> result = service.publishOptimizedSource(
                projectId, taskId, taskCreator, root.resolve("run-repo"), "run-commit",
                optimizedTreeMatchingHead());

        assertThat(result).containsEntry("status", "WORKSPACE_UNAVAILABLE");
        verify(leases, never()).claimOptimizeRepair(any(), any(), any(), any(), anyLong(), any());
    }
}
