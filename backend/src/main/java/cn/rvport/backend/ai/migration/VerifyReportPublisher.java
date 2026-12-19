package cn.rvport.backend.ai.migration;

import cn.rvport.backend.source.baseline.ManagedSourceGit;
import cn.rvport.backend.source.baseline.ManagedGitProcess;
import cn.rvport.backend.source.baseline.SourceLeaseService;
import cn.rvport.backend.source.baseline.SourcePublicationService;
import cn.rvport.backend.source.baseline.SourceRepairRepository;
import cn.rvport.backend.source.baseline.SourceWorkspace;
import cn.rvport.backend.source.baseline.SourceWorkspaceRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.jooq.JSONB;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 验证报告发布（修订 5）：验证成功收尾后把 output/verify/test/&lt;目标&gt;/ 下的
 * report.md 与 coverage.txt 覆盖更新进项目源码树 docs/verification/&lt;目标&gt;/，
 * 经 MANUAL_REPAIR 租约 + publish 原子回灌——源码管理提交历史可见、文件可浏览。
 *
 * <p>设计约束（对齐 autoPublishFix 哲学）：报告发布是收尾增强动作，任何失败
 * （真分叉/租约/发布异常）降级为 SKIPPED/FAILED 状态字段，绝不推翻验证结论。
 * 覆盖语义：同目标多轮验证覆盖更新为最新一份，目录不随迭代膨胀。噪声文件
 * （run.log/build.log/expected.out/actual.out/驱动源件）不入源码——完整产物
 * 走 VERIFY_REPORT tar.gz 下载。
 */
@Service
public class VerifyReportPublisher {

    /** 入源码的报告文件白名单：只拷贝这两类，其余验证产物走下载通道。 */
    private static final java.util.Set<String> PUBLISHED_FILES =
            java.util.Set.of("report.md", "coverage.txt");

    private final SourceWorkspaceRepository workspaces;
    private final MigrationRepoService repo;
    private final ManagedSourceGit projectGit;
    private final SourceLeaseService leases;
    private final SourcePublicationService publications;
    private final AiMigrationVerifyRepository verifyRepository;
    private final AiMigrationWorkspaceGateway workspaceGateway;
    private final cn.rvport.backend.project.ProjectAccessService projectAccessService;

    public VerifyReportPublisher(SourceWorkspaceRepository workspaces, MigrationRepoService repo,
            ManagedSourceGit projectGit, SourceLeaseService leases,
            SourcePublicationService publications, AiMigrationVerifyRepository verifyRepository,
            AiMigrationWorkspaceGateway workspaceGateway,
            cn.rvport.backend.project.ProjectAccessService projectAccessService) {
        this.workspaces = workspaces;
        this.repo = repo;
        this.projectGit = projectGit;
        this.leases = leases;
        this.publications = publications;
        this.verifyRepository = verifyRepository;
        this.workspaceGateway = workspaceGateway;
        this.projectAccessService = projectAccessService;
    }

    /**
     * 把验证报告覆盖更新进项目源码树。
     *
     * @param projectId 项目 id
     * @param actor 验证任务创建者（租约 actor）
     * @param verifyTaskId 验证任务 id（租约溯源）
     * @param runRepoPath run 仓库工作树
     * @param testDir 验证产物根（output/verify/test）
     * @param runShortHash run 短哈希（幂等键成分）
     * @return status=PUBLISHED（projectCommit/sourceRevisionId）| SKIPPED（无产物/分叉）| FAILED（含 reason）
     */
    public Map<String, Object> publishReports(UUID projectId, UUID actor, UUID verifyTaskId,
            Path runRepoPath, Path testDir, String runShortHash) {
        var result = new LinkedHashMap<String, Object>();
        try {
            if (!Files.isDirectory(testDir)) {
                result.put("status", "SKIPPED");
                return result;
            }
            SourceWorkspace workspace = workspaces.find(projectId)
                    .orElseThrow(() -> cn.rvport.backend.source.baseline.SourceWorkspace
                            .conflict("SOURCE_WORKSPACE_UNINITIALIZED"));
            // 快进判定（对齐编辑保存修订 4）：项目 head 树能在 run 仓库中找到同 source 树的
            // 提交 → 项目 head 来自本 run 的发布，报告覆盖是合法快进；找不到（外部推进）→ SKIPPED。
            String projectHeadTree = projectGit.tree(
                    Path.of(workspace.repositoryPath()), workspace.headCommit());
            if (!repo.hasCommitWithSourceTree(runRepoPath, projectHeadTree)) {
                result.put("status", "SKIPPED");
                result.put("reason", "SOURCE_WORKSPACE_CHANGED");
                return result;
            }
            // 复制报告进 run 仓库 source/docs/verification/<目标>/（覆盖更新），打 manual 提交
            int copied = copyReports(runRepoPath, testDir);
            if (copied == 0) {
                result.put("status", "SKIPPED");
                return result;
            }
            String commit = repo.commit(runRepoPath, "manual", "end", "rvport-agent",
                    "verify-report", false);
            String runHead = repo.headHashOrThrow(runRepoPath);
            String idempotencyKey = "verify-report-" + runShortHash + "-" + runHead;
            String requestHash = cn.rvport.backend.report.review.SourceSelection.hash(
                    (idempotencyKey + ":" + commit).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var session = leases.claimManual(projectId, actor, workspace.headCommit(),
                    workspace.version(), JSONB.valueOf(new com.fasterxml.jackson.databind.ObjectMapper()
                            .writeValueAsString(Map.of(
                                    "kind", "verify-report",
                                    "targets", copied))));
            Path temp = Files.createTempDirectory(
                    Path.of(workspace.repositoryPath()).toAbsolutePath().getParent(), "verify-report-");
            try {
                var materializer = new ManagedSourceGit(new ManagedGitProcess());
                var runGitDir = runRepoPath.resolve(".git");
                String tree = materializer.runSourceTree(runGitDir, runHead);
                Path source = temp.resolve("source");
                materializer.materialize(runGitDir, tree, source);
                Map<String, Object> published = publications.publish(session, null, source,
                        idempotencyKey, requestHash,
                        "验证报告更新 / Verification report update", "Verification report update");
                if ("PUBLISHED".equals(published.get("status"))) {
                    result.put("status", "PUBLISHED");
                    result.put("projectCommit", String.valueOf(published.get("commit")));
                    result.put("sourceRevisionId", String.valueOf(published.get("sourceRevisionId")));
                    result.put("targets", copied);
                    return result;
                }
                // NO_CHANGES：报告内容与项目 head 一致（重复验证未改报告），租约已释放
                result.put("status", "PUBLISHED");
                Object noChangeCommit = published.get("commit");
                if (noChangeCommit != null) {
                    result.put("projectCommit", String.valueOf(noChangeCommit));
                }
                result.put("targets", copied);
                return result;
            } finally {
                deleteTree(temp);
            }
        } catch (IOException | RuntimeException failure) {
            result.put("status", "FAILED");
            result.put("reason", failure.toString());
            return result;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            result.put("status", "FAILED");
            result.put("reason", "interrupted");
            return result;
        }
    }

    /** 复制各目标的 report.md/coverage.txt 到 run 仓库 source/docs/verification/<目标>/，返回拷贝的目标数。 */
    private int copyReports(Path runRepoPath, Path testDir) throws IOException {
        int targets = 0;
        try (Stream<Path> targetDirs = Files.list(testDir)) {
            for (Path targetDir : targetDirs.filter(Files::isDirectory).toList()) {
                String targetName = targetDir.getFileName().toString();
                boolean copiedAny = false;
                for (String file : PUBLISHED_FILES) {
                    Path source = targetDir.resolve(file);
                    if (!Files.isRegularFile(source)) {
                        continue;
                    }
                    Path destination = runRepoPath.resolve("source")
                            .resolve("docs").resolve("verification")
                            .resolve(targetName).resolve(file);
                    Files.createDirectories(destination.getParent());
                    Files.copy(source, destination,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    copiedAny = true;
                }
                if (copiedAny) {
                    targets++;
                }
            }
        }
        return targets;
    }

    /** 删除本服务刚分配的私有临时目录（不跟随符号链接）。 */
    private static void deleteTree(Path candidate) throws IOException {
        if (!Files.exists(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(candidate, new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(Path file,
                    java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult postVisitDirectory(Path directory,
                    IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(directory);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    /** 报告读取视图：目标名 + 报告/覆盖率文本（读不到的文件为 null）。 */
    public record VerificationReportView(String target, String report, String coverage) {
    }

    /**
     * 读取已发布进 run 仓库 source/docs/verification/ 的验证报告（②步面板「查看报告」数据源）。
     * 目录不存在（旧 run / 发布 SKIPPED）返回空列表。
     */
    public List<VerificationReportView> readReports(Path runRepoPath) throws IOException, InterruptedException {
        Path docsDir = runRepoPath.resolve("source").resolve("docs").resolve("verification");
        if (!Files.isDirectory(docsDir)) {
            return List.of();
        }
        var views = new java.util.ArrayList<VerificationReportView>();
        try (Stream<Path> targets = Files.list(docsDir)) {
            for (Path targetDir : targets.filter(Files::isDirectory).sorted().toList()) {
                views.add(new VerificationReportView(
                        targetDir.getFileName().toString(),
                        readOrNull(targetDir.resolve("report.md")),
                        readOrNull(targetDir.resolve("coverage.txt"))));
            }
        }
        return views;
    }

    /**
     * 按 verifyRunId 读取已发布的验证报告（②步面板「查看报告」端点用）：
     * 归属校验（跨项目 404 不泄露存在性）→ 定位 run 仓库 → 读 source/docs/verification/。
     */
    public List<VerificationReportView> readReportsFor(UUID verifyRunId, UUID actorUserId,
            boolean superAdmin) throws IOException, InterruptedException {
        var run = verifyRepository.findRun(verifyRunId)
                .orElseThrow(() -> new cn.rvport.backend.common.error.ApiException(
                        HttpStatus.NOT_FOUND, "AI_MIGRATION_VERIFY_RUN_NOT_FOUND",
                        "构建验证运行不存在 / Verification run not found"));
        projectAccessService.requireProjectAccess(run.projectId(), actorUserId, superAdmin);
        return readReports(workspaceGateway.repoPath(run.migrationRunId()));
    }

    private String readOrNull(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readString(file) : null;
        } catch (IOException failure) {
            return null;
        }
    }
}
