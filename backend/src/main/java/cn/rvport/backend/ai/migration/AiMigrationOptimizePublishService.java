package cn.rvport.backend.ai.migration;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.source.baseline.ManagedSourceGit;
import cn.rvport.backend.source.baseline.SourceLeaseService;
import cn.rvport.backend.source.baseline.SourcePublicationService;
import cn.rvport.backend.source.baseline.SourceRepairSession;
import cn.rvport.backend.source.baseline.SourceWorkspace;
import cn.rvport.backend.source.baseline.SourceWorkspaceRepository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.jooq.JSONB;
import org.springframework.stereotype.Service;

/**
 * 性能优化自动发布（OPTIMIZE_REPAIR 通道，修订 1）：优化任务收尾时把优化副本发布进项目工作区。
 * 与编辑器保存同构的快进语义（spec §4.1）——分叉判定看【run 仓库优化后 source 子树 SHA】是否等于
 * 项目 head 树 SHA（跨仓库同内容同 SHA）；相等才发布（快进），分叉则降级不发布（优化保留在 run 仓库，
 * appliedCommit 仍可审计，用户可手工处理）。
 *
 * <p>发布链：claimOptimizeRepair（task 溯源 optimize 任务，attempt 空，fencing 靠租约）→
 * 物化优化树 → publications.publish 原子回灌（advanceHead CAS + source_commit_records
 * origin=OPTIMIZE_REPAIR）。发布失败降级为状态字段返回——调用方（OptimizeRuntime）记日志，
 * 不推翻优化结论（报告与 run 仓库落盘均已完成）。
 */
@Service
public class AiMigrationOptimizePublishService {

    private static final com.fasterxml.jackson.databind.ObjectMapper IDENTITY_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private final SourceWorkspaceRepository workspaces;
    private final ManagedSourceGit projectGit;
    private final SourceLeaseService leases;
    private final SourcePublicationService publications;
    private final AiMigrationWorkspaceGateway gateway;

    public AiMigrationOptimizePublishService(SourceWorkspaceRepository workspaces, ManagedSourceGit projectGit,
            SourceLeaseService leases, SourcePublicationService publications,
            AiMigrationWorkspaceGateway gateway) {
        this.workspaces = workspaces;
        this.projectGit = projectGit;
        this.leases = leases;
        this.publications = publications;
        this.gateway = gateway;
    }

    /**
     * 发布优化副本到项目工作区。任何失败都降级为 status 字段返回，绝不抛出——
     * 发布是优化任务收尾的增强动作，不是终态判定的一部分。
     *
     * @param runRepoPath    迁移 run 仓库路径（.git 在其下，供跨仓库树 SHA 读取）
     * @param runResultCommit run 仓库优化落盘后的提交（审计锚点 + 快进守卫基准——守卫取其【父提交】的
     *                        source 树：优化前基线树 == 项目 head 树即快进安全；优化后树含优化改动，
     *                        与项目 head 必然不同，不可作守卫）
     * @param optimizedSource 优化副本目录（内容 == 期望的项目 source/ 树）
     * @return status=PUBLISHED（含 projectCommit/sourceRevisionId）| FAST_FORWARD_BLOCKED（分叉）
     *         | PUBLISH_FAILED（含 reason）| WORKSPACE_UNAVAILABLE（工作区未初始化/不可用）
     */
    public Map<String, Object> publishOptimizedSource(UUID projectId, UUID taskId, UUID taskCreator,
            Path runRepoPath, String runResultCommit, Path optimizedSource) {
        var result = new LinkedHashMap<String, Object>();
        SourceWorkspace workspace;
        try {
            workspace = workspaces.find(projectId).orElse(null);
        } catch (RuntimeException lookupFailure) {
            return status(result, "WORKSPACE_UNAVAILABLE", lookupFailure.getMessage());
        }
        if (workspace == null) {
            return status(result, "WORKSPACE_UNAVAILABLE", "项目源码工作区未初始化");
        }
        // 快进守卫：run【优化前基线树】vs 项目 head 树（同内容同 SHA）。基准取 runResultCommit
        // 的父提交 source 树——它就是优化生效前的工作区状态（编辑器保存 aiCommit 语义的对齐）；
        // 若拿优化后树比对，含优化改动必然不等，守卫将永远拒绝。
        String runTree;
        String headTree;
        try {
            Path repository = Path.of(workspace.repositoryPath());
            // requireCommit 拒绝 `^` 后缀——先解析父提交哈希（ManagedSourceGit.parentOf）
            String parentCommit = projectGit.parentOf(runRepoPath.resolve(".git"), runResultCommit);
            runTree = projectGit.runSourceTree(runRepoPath.resolve(".git"), parentCommit);
            headTree = projectGit.tree(repository, workspace.headCommit());
        } catch (RuntimeException guardFailure) {
            return status(result, "FAST_FORWARD_BLOCKED", String.valueOf(guardFailure.getMessage()));
        }
        if (!runTree.equals(headTree)) {
            return status(result, "FAST_FORWARD_BLOCKED",
                    "项目工作区已前进，优化基于旧源码；请查看优化报告手工采纳");
        }
        String idempotencyKey = "optimize-" + taskId + "-" + runResultCommit;
        String requestHash = cn.rvport.backend.report.review.SourceSelection.hash(
                (idempotencyKey + ":" + runTree).getBytes(StandardCharsets.UTF_8));
        Path candidate;
        try {
            candidate = Files.createTempDirectory(
                    Path.of(workspace.repositoryPath()).toAbsolutePath().getParent(), "optimize-publish-");
        } catch (IOException materializeFailure) {
            return status(result, "PUBLISH_FAILED", materializeFailure.getMessage());
        }
        try {
            // 发布内容 = 优化副本目录（运行时传入的 optimizedSource 已是解析后的工程根）；
            // runTree 只用于守卫比对，不物化——物化守卫树会把优化改动丢掉（NO_CHANGES 空发布）。
            // walkFileTree 两阶段：preVisitDirectory 预建目标目录树，visitFile 复制文件。
            Path source = candidate.resolve("source");
            Files.createDirectories(source);
            Files.walkFileTree(optimizedSource, new java.nio.file.SimpleFileVisitor<>() {
                @Override public java.nio.file.FileVisitResult preVisitDirectory(java.nio.file.Path directory,
                        java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                    Files.createDirectories(source.resolve(optimizedSource.relativize(directory)));
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                @Override public java.nio.file.FileVisitResult visitFile(java.nio.file.Path file,
                        java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                    Path destination = source.resolve(optimizedSource.relativize(file));
                    Files.createDirectories(destination.getParent());
                    Files.copy(file, destination,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
            String identity;
            try {
                identity = IDENTITY_MAPPER.writeValueAsString(Map.of(
                        "optimizeTaskId", taskId.toString(), "migrationRunRepo", runRepoPath.toString(),
                        "runResultCommit", runResultCommit));
            } catch (com.fasterxml.jackson.core.JsonProcessingException jsonFailure) {
                throw new IllegalStateException("OPTIMIZE_PUBLISH_IDENTITY_FAILED", jsonFailure);
            }
            SourceRepairSession session = leases.claimOptimizeRepair(projectId, taskCreator, taskId,
                    workspace.headCommit(), workspace.version(), JSONB.valueOf(identity));
            Map<String, Object> published = publications.publish(session, null, source, idempotencyKey,
                    requestHash, "AI 性能优化 / Performance optimization", "Performance optimization");
            if ("PUBLISHED".equals(published.get("status"))) {
                result.put("status", "PUBLISHED");
                result.put("projectCommit", String.valueOf(published.get("commit")));
                result.put("sourceRevisionId", String.valueOf(published.get("sourceRevisionId")));
                result.put("workspaceState", "BASELINE_PENDING");
                return result;
            }
            // NO_CHANGES：优化内容与项目 head 一致（幂等重试），租约已由 publish 释放
            result.put("status", String.valueOf(published.get("status")));
            result.put("projectCommit", String.valueOf(published.get("commit")));
            return result;
        } catch (IOException | RuntimeException publishFailure) {
            return status(result, "PUBLISH_FAILED",
                    publishFailure.getClass().getSimpleName() + ": " + publishFailure.getMessage());
        } finally {
            // 物化临时目录清理（publish 已取走内容或失败，均不再需要）
            try (var paths = Files.walk(candidate)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            } catch (IOException cleanupFailure) {
                // best-effort；残留目录与 verify-fix 同形态可接受
            }
        }
    }

    private Map<String, Object> status(Map<String, Object> result, String status, String reason) {
        result.put("status", status);
        if (reason != null && !reason.isBlank()) {
            result.put("reason", reason);
        }
        return result;
    }
}
