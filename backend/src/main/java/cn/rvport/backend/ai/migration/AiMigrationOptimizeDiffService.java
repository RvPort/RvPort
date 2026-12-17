package cn.rvport.backend.ai.migration;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.project.ProjectAccessService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 性能优化 diff 预览（第③步审查，修订 3）：提取 appliedCommit 相对父提交的改动，
 * 形态与验证修复通道 fixDiff 同构（hasDiff/files/patch）——前端 FileReview 复用同一数据契约。
 * 无落盘（appliedCommit 缺失：FAIL 出口或旧 run）→ noDiff 正常形态。
 */
@Service
public class AiMigrationOptimizeDiffService {

    /** 优化 diff 视图（与 AiMigrationVerifyFixService.FixDiffView 同构，前端共用审阅组件）。 */
    public record OptimizeDiffView(
            boolean hasDiff,
            List<String> files,
            String patch) {

        public static OptimizeDiffView noDiff() {
            return new OptimizeDiffView(false, null, null);
        }
    }

    private final AiMigrationOptimizeRepository optimizeRepository;
    private final ProjectAccessService projectAccessService;
    private final AiMigrationWorkspaceGateway gateway;
    private final MigrationRepoService migrationRepoService;

    public AiMigrationOptimizeDiffService(AiMigrationOptimizeRepository optimizeRepository,
            ProjectAccessService projectAccessService, AiMigrationWorkspaceGateway gateway,
            MigrationRepoService migrationRepoService) {
        this.optimizeRepository = optimizeRepository;
        this.projectAccessService = projectAccessService;
        this.gateway = gateway;
        this.migrationRepoService = migrationRepoService;
    }

    /** 优化 diff 预览：归属校验同 getOptimization（404 不泄露存在性）；diff 提取失败 fail-open 为 noDiff。 */
    public OptimizeDiffView optimizeDiff(UUID optimizeRunId, UUID actorUserId, boolean superAdmin) {
        AiMigrationOptimizeRunView run = optimizeRepository.findRun(optimizeRunId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_OPTIMIZE_RUN_NOT_FOUND",
                        "性能优化运行不存在 / Optimization run not found"));
        projectAccessService.requireProjectAccess(run.projectId(), actorUserId, superAdmin);
        Object applied = run.summary() == null ? null : run.summary().get("appliedCommit");
        if (!(applied instanceof String appliedCommit) || appliedCommit.isBlank()) {
            return OptimizeDiffView.noDiff();
        }
        try {
            Path repo = gateway.repoPath(run.migrationRunId());
            // diff 基准 = 落盘 commit 的父（优化前基线），与发布快进守卫同一语义
            String patch = migrationRepoService.rangePatchFromParent(repo, appliedCommit);
            if (patch == null || patch.isBlank()) {
                return OptimizeDiffView.noDiff();
            }
            return new OptimizeDiffView(true, filesFromPatch(patch), patch);
        } catch (IOException | InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            // fail-open（预览语义）：仓库不可达/提取失败按无 diff 处理，与 reflowFixPatch 同口径
            return OptimizeDiffView.noDiff();
        }
    }

    /** unified diff 文件清单：+++ b/ 行提取（跳过 /dev/null）。 */
    static List<String> filesFromPatch(String patch) {
        return patch.lines()
                .filter(line -> line.startsWith("+++ b/"))
                .map(line -> line.substring(6).trim())
                .distinct()
                .toList();
    }
}
