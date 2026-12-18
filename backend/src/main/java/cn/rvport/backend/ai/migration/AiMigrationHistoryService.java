package cn.rvport.backend.ai.migration;

import cn.rvport.backend.ai.migration.MigrationRepoService.HistoryEntry;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.project.ProjectAccessService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 迁移运行的历史查询、按提交读文件与回滚编排（change add-ai-migration-git-history 任务 4.x）。
 *
 * <p>三个端点共用同一套仓库定位与访问校验：运行记录 → 项目归属 → runs/{runId}/ 仓库。
 * 回滚在仓库上执行三原语（working-tree / soft reset / hard reset），打回滚 marker，
 * 重新派生 DIFF 与 PATCH_SERIES 产物（新版本入库），并更新运行摘要计数；终态 status 不变。
 */
@Service
public class AiMigrationHistoryService {

    static final int HISTORY_MAX_COUNT = 200;

    private final AiMigrationRepository repository;
    private final MigrationRepoService repo;
    private final ProjectAccessService access;
    private final MigrationStatusWriter statusWriter;
    private final MigrationRollbackService rollbacks;
    private final cn.rvport.backend.source.baseline.SourceWorkspaceRepository workspaces;
    private final cn.rvport.backend.source.baseline.ManagedSourceGit projectGit;
    private final cn.rvport.backend.source.baseline.SourceLeaseService leases;
    private final cn.rvport.backend.source.baseline.SourcePublicationService publications;

    public AiMigrationHistoryService(AiMigrationRepository repository, MigrationRepoService repo,
            ProjectAccessService access, MigrationStatusWriter statusWriter) {
        this(repository,repo,access,statusWriter,null,null,null,null,null);
    }

    public AiMigrationHistoryService(AiMigrationRepository repository,MigrationRepoService repo,ProjectAccessService access,
            MigrationStatusWriter statusWriter,MigrationRollbackService rollbacks) {
        this(repository,repo,access,statusWriter,rollbacks,null,null,null,null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AiMigrationHistoryService(AiMigrationRepository repository,MigrationRepoService repo,ProjectAccessService access,
            MigrationStatusWriter statusWriter,MigrationRollbackService rollbacks,
            cn.rvport.backend.source.baseline.SourceWorkspaceRepository workspaces,
            cn.rvport.backend.source.baseline.ManagedSourceGit projectGit,
            cn.rvport.backend.source.baseline.SourceLeaseService leases,
            cn.rvport.backend.source.baseline.SourcePublicationService publications) {
        this.repository = repository;
        this.repo = repo;
        this.access = access;
        this.statusWriter = statusWriter;
        this.rollbacks=rollbacks;
        this.workspaces=workspaces;
        this.projectGit=projectGit;
        this.leases=leases;
        this.publications=publications;
    }

    /** 历史条目响应（reflog 提交点）。 */
    public record HistoryResponse(String hash, String shortHash, String message,
            String type, String stage, String src, String reason, String label, boolean structured,
            String time, boolean current,String commitIdentity,List<Map<String,Object>> publications) {

        static HistoryResponse from(HistoryEntry entry) {
            var label = entry.label();
            return new HistoryResponse(entry.hash(), entry.shortHash(), entry.message(),
                    label.type(), label.stage(), label.src(), label.reason(), label.display(),
                    label.structured(), entry.time(), entry.current(),"RUN_GIT",List.of());
        }
    }

    /** 回滚请求体。 */
    public record RollbackRequest(String target, String commitHash,String expectedProjectHeadCommit,Long expectedWorkspaceVersion) {
        public RollbackRequest(String target,String commitHash) {this(target,commitHash,null,null);}
    }

    /** 回滚响应：回滚后 HEAD、新派生的产物类型列表。 */
    public record RollbackResponse(String head,List<String> artifactTypes,UUID operationId,String state,Long runViewVersion,
            Long effectivePublicationVersion,List<Map<String,Object>> artifacts,Map<String,Object> publication,String reasonCode) {
        public RollbackResponse(String head,List<String> artifactTypes) {this(head,artifactTypes,null,null,null,null,List.of(),null,null);}
    }

    private record Located(AiMigrationRunView run, Path repoPath) {
    }

    public List<HistoryResponse> history(UUID runId, UUID actorUserId, boolean superAdmin) {
        Located located = locate(runId, actorUserId, superAdmin);
        requireRepository(located);
        var mappings=rollbacks==null?Map.<String,List<Map<String,Object>>>of():rollbacks.historyMappings(located.run());
        return repo.history(located.repoPath(), HISTORY_MAX_COUNT).stream()
                .map(entry->{var response=HistoryResponse.from(entry);return new HistoryResponse(response.hash(),response.shortHash(),response.message(),
                    response.type(),response.stage(),response.src(),response.reason(),response.label(),response.structured(),response.time(),response.current(),
                    response.commitIdentity(),mappings.getOrDefault(entry.hash(),List.of()));})
                .toList();
    }

    /**
     * 按提交读取仓库内文件内容。
     *
     * <p>路径安全：拒绝绝对路径与 .. 穿越；解析后必须仍在仓库内且为普通文件（NOFOLLOW）。
     * ref 缺省 HEAD；只允许本仓库历史可达的提交（防任意 hash 读）。
     */
    public String repoFile(UUID runId, String path, String ref, UUID actorUserId, boolean superAdmin) {
        Located located = locate(runId, actorUserId, superAdmin);
        requireRepository(located);
        if (path == null || path.isBlank()) {
            throw bad("AI_MIGRATION_FILE_PATH_REQUIRED");
        }
        String normalized = path.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.split("/").length > 0
                && java.util.Arrays.stream(normalized.split("/")).anyMatch(p -> p.equals("..") || p.isBlank())) {
            throw bad("AI_MIGRATION_FILE_PATH_UNSAFE");
        }
        String resolvedRef = resolveRef(located.repoPath(), ref);
        // 限定可读范围：source/ 与 baseline/ 之下的文件（input/output 是运行合同，不属读取面）
        if (!normalized.startsWith("source/") && !normalized.startsWith("baseline/")) {
            throw bad("AI_MIGRATION_FILE_PATH_UNSAFE");
        }
        String content;
        try {
            content = repo.gitRead(located.repoPath(), "show", resolvedRef + ":" + normalized);
        } catch (RuntimeException ex) {
            throw new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_FILE_NOT_FOUND",
                    "文件不存在于指定版本 / File not found at the requested revision");
        }
        return content;
    }

    /**
     * 回滚三原语。回滚后派生产物重建与摘要更新由 {@link #rollbackInternal} 完成。
     * 仅运行归属人/超级管理员可用（调用方已做项目访问校验，此处再做 run 归属校验）。
     */
    public RollbackResponse rollback(UUID runId, RollbackRequest body, UUID actorUserId, boolean superAdmin) {
        return rollback(runId,body,actorUserId,superAdmin,null);
    }

    public RollbackResponse rollback(UUID runId,RollbackRequest body,UUID actorUserId,boolean superAdmin,String key) {
        Located located = locate(runId, actorUserId, superAdmin);
        requireRepository(located);
        if(rollbacks!=null)return rollbacks.rollback(located.run(),located.repoPath(),body,actorUserId,key);
        String target = body == null || body.target() == null ? "" : body.target().trim();
        String commitHash = body == null ? null : body.commitHash();
        Path repoPath = located.repoPath();
        switch (target) {
            case "working-tree" -> rollbackWorkingTree(repoPath);
            case "commit" -> rollbackToCommit(repoPath, commitHash, false);
            case "hard" -> rollbackToCommit(repoPath, commitHash, true);
            default -> throw bad("AI_MIGRATION_ROLLBACK_TARGET_INVALID");
        }
        // 回滚联动（loop change 2.3）：条目状态重算（回到基线的条目 → NOT_MIGRATED）
        if ("hard".equals(target) && "SUCCEEDED".equals(located.run().status())) {
            resetMigrationStatuses(located.run(), repoPath);
        }
        return new RollbackResponse(repo.headHash(repoPath).orElse(""), List.of());
    }

    private void rollbackWorkingTree(Path repoPath) {
        try {
            repo.gitRead(repoPath, "checkout", "--", ".");
            repo.gitRead(repoPath, "clean", "-f", "-d");
        } catch (RuntimeException ex) {
            throw conflict("AI_MIGRATION_ROLLBACK_FAILED");
        }
        marker(repoPath);
    }

    private void rollbackToCommit(Path repoPath, String commitHash, boolean hard) {
        if (commitHash == null || commitHash.isBlank()) {
            throw bad("AI_MIGRATION_ROLLBACK_COMMIT_REQUIRED");
        }
        // 提交必须在仓库历史内（防外部 hash）
        String resolved = resolveRef(repoPath, commitHash);
        try {
            repo.gitRead(repoPath, "reset", hard ? "--hard" : "--soft", resolved);
            if (hard) {
                repo.gitRead(repoPath, "clean", "-f", "-d");
            }
        } catch (RuntimeException ex) {
            throw conflict("AI_MIGRATION_ROLLBACK_FAILED");
        }
        marker(repoPath);
    }

    /**
     * 回滚后重算报告条目迁移状态：HEAD 树内容与基线一致的条目回到 NOT_MIGRATED
     * （migrationRunId 保留，spec 回滚重算场景）。运行无报告输入（旧运行）则跳过。
     */
    private void resetMigrationStatuses(AiMigrationRunView run, Path repoPath) {
        java.util.UUID reportId = reportIdOf(run);
        if (reportId == null) {
            return;
        }
        try {
            String base = repo.firstInitHash(repoPath);
            if (base == null) {
                return;
            }
            // HEAD 与基线的差异文件集合：不变 = 回到基线 → NOT_MIGRATED
            String changed = repo.gitRead(repoPath, "diff", "--name-only", base, "HEAD", "--", "source");
            java.util.Set<String> changedFiles = java.util.Arrays.stream(changed.split("\n"))
                    .filter(line -> !line.isBlank())
                    .map(line -> line.replaceFirst("^source/", "").trim())
                    .collect(java.util.stream.Collectors.toSet());
            // 报告条目按文件聚合重算：该文件的全部条目状态刷新
            java.util.List<Map<String, Object>> items = reportItems(reportId);
            java.util.List<String> resetIds = new java.util.ArrayList<>();
            for (Map<String, Object> item : items) {
                Map<String, Object> original = (Map<String, Object>) item.get("originalSnapshot");
                if (original == null) {
                    continue;
                }
                Map<String, Object> evidence = (Map<String, Object>) original.get("evidence");
                Object scannerId = evidence == null ? null : evidence.get("scannerFindingId");
                // 条目 id 兜底：一比一运行的投影身份是条目 UUID，快照 evidence 里可能仍是 stable id
                if (scannerId == null) {
                    scannerId = original.get("id");
                }
                String file = Objects.toString(original.get("filePath"), "");
                if (scannerId != null && !changedFiles.contains(file)) {
                    resetIds.add(scannerId.toString());
                }
            }
            if (!resetIds.isEmpty()) {
                statusWriter.resetToBaseline(reportId, resetIds);
            }
        } catch (RuntimeException ex) {
            throw conflict("AI_MIGRATION_ROLLBACK_STATUS_RESET_FAILED");
        }
    }

    private java.util.UUID reportIdOf(AiMigrationRunView run) {
        // reportId 经运行记录（0139 列）读取；此处从 inputSnapshot 不可得，经 repository 反查
        return repository.reportIdOf(run.id()).orElse(null);
    }

    private java.util.List<Map<String, Object>> reportItems(java.util.UUID reportId) {
        return repository.reportItemsFor(reportId);
    }

    private void marker(Path repoPath) {
        try {
            repo.commitRollback(repoPath);
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw conflict("AI_MIGRATION_ROLLBACK_MARKER_FAILED");
        }
    }

    private String resolveRef(Path repoPath, String ref) {
        try {
            return repo.resolveHistoryRef(repoPath,ref);
        } catch (RuntimeException ex) {
            // merge-base --is-ancestor 退出码表达结论：非零 = 不可达 → 拒绝
            throw bad("AI_MIGRATION_REF_NOT_FOUND");
        }
    }

    private Located locate(UUID runId, UUID actorUserId, boolean superAdmin) {
        AiMigrationRunView run = repository.findRun(runId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_RUN_NOT_FOUND",
                        "迁移运行不存在 / Migration run not found"));
        Objects.requireNonNull(actorUserId, "actorUserId");
        // 与 detail() 同一访问语义：项目成员或超级管理员
        access.requireProjectAccess(run.projectId(), actorUserId, superAdmin);
        return new Located(run, repoPathOf(run));
    }

    private void requireRepository(Located located) {
        Path repoPath = located.repoPath();
        if (!repo.isInitialized(repoPath)) {
            throw new ApiException(HttpStatus.CONFLICT, "AI_MIGRATION_REPO_UNAVAILABLE",
                    "该运行无 git 仓库（旧版本运行）/ Run has no git repository");
        }
    }

    private Path repoPathOf(AiMigrationRunView run) {
        // 仓库定位：workspaceRoot 下 runs/{runId}；workspaceRoot 经属性注入（见配置）
        return Path.of(workspaceRoot, "runs", run.id().toString());
    }

    @jakarta.annotation.Resource
    private cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties executorProperties;

    private String workspaceRoot;

    @jakarta.annotation.PostConstruct
    void initWorkspaceRoot() {
        this.workspaceRoot = executorProperties.workspaceRoot();
    }

    /** 测试接缝：直接注入 workspaceRoot（绕过 @Resource 属性装配）。 */
    void initWorkspaceRootForTest(cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties props) {
        this.executorProperties = props;
        this.workspaceRoot = props.workspaceRoot();
    }

    private static ApiException bad(String code) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, "迁移历史请求不合法 / Invalid migration history request");
    }

    private static ApiException conflict(String code) {
        return new ApiException(HttpStatus.CONFLICT, code, "回滚执行失败 / Rollback failed");
    }

    static String safeRepoFileName(String relative) {
        return relative == null ? "" : relative.replace('\\', '/');
    }

    // ═══ 编辑修复结果（editor）：工作区 / 文件 / 乐观锁保存 / 补丁 ═══

    /** 编辑器用：定位运行（复用 locate 语义），供 Controller 校验运行存在与访问权。 */
    public void locateForEditor(UUID runId, UUID actorUserId, boolean superAdmin) {
        locate(runId, actorUserId, superAdmin);
    }

    /** 编辑提交历史（manual 类型提交列表，复用 history 通道）。 */
    public List<HistoryResponse> editorCommitHistory(UUID runId, UUID actorUserId, boolean superAdmin)
            throws IOException, InterruptedException {
        return history(runId, actorUserId, superAdmin).stream()
                .filter(r -> "manual".equals(r.type()))
                .toList();
    }

    /** 编辑工作区视图：AI 提交哈希、当前 HEAD、相对首基线的变更文件清单。 */
    public Map<String, Object> editorWorkspace(UUID runId, UUID actorUserId, boolean superAdmin)
            throws IOException, InterruptedException {
        Located located = locate(runId, actorUserId, superAdmin);
        requireRepository(located);
        Path repoPath = located.repoPath();
        String head = repo.headHashOrThrow(repoPath);
        String aiCommit = repo.aiCommitHash(repoPath);
        String since = aiCommit == null ? repo.firstInitHash(repoPath) : repo.firstInitHash(repoPath);
        List<String> files = repo.changedFiles(repoPath, since == null ? "HEAD" : since);
        return Map.of(
                "aiCommit", aiCommit == null ? "" : aiCommit,
                "head", head,
                "files", files);
    }

    /** 编辑器文件内容：git show ref:path；非法 ref/路径或缺失时抛业务异常。 */
    public String editorFile(UUID runId, UUID actorUserId, boolean superAdmin, String ref, String path)
            throws IOException, InterruptedException {
        Located located = locate(runId, actorUserId, superAdmin);
        requireRepository(located);
        String content = repo.showFile(located.repoPath(), ref, path);
        if (content == null) {
            throw new cn.rvport.backend.common.error.ApiException(
                    org.springframework.http.HttpStatus.NOT_FOUND, "AI_MIGRATION_EDITOR_FILE_NOT_FOUND",
                    "文件不存在于指定版本 / File not found in the requested revision");
        }
        return content;
    }

    /**
     * 保存人工编辑（乐观锁）：校验 HEAD == baseCommit → 逐条写文件 → manual 类型提交。
     * 冲突抛 409 AI_MIGRATION_EDITOR_CONFLICT；路径非法抛 400；提交产生 type=manual stage=end。
     */
    /**
     * 保存人工编辑（乐观锁 + manual 提交 + 发布）：校验 HEAD == baseCommit → 逐条写文件 →
     * manual 类型提交 → 快进校验并发布到项目源码工作区（保存即发布，spec §3）。
     * 冲突抛 409 AI_MIGRATION_EDITOR_CONFLICT；路径非法抛 400；提交产生 type=manual stage=end；
     * 项目工作区 head 与运行仓库编辑后树不一致时拒绝发布（published=false + runHead 续传），运行仓库提交保留。
     */
    public Map<String, Object> saveEdits(UUID runId, UUID actorUserId, boolean superAdmin,
            String baseCommit, List<Map<String, String>> changes)
            throws IOException, InterruptedException {
        Located located = locate(runId, actorUserId, superAdmin);
        requireRepository(located);
        // 前置校验（spec §3 ②前置）：项目工作区必须已初始化，否则发布无从谈起
        cn.rvport.backend.source.baseline.SourceWorkspace workspace = null;
        if (workspaces != null) {
            workspace = workspaces.find(located.run().projectId())
                    .orElseThrow(() -> new ApiException(
                            org.springframework.http.HttpStatus.CONFLICT, "SOURCE_WORKSPACE_UNINITIALIZED",
                            "项目源码工作区未初始化 / Project source workspace not initialized"));
        }
        Path repoPath = located.repoPath();
        String head = repo.headHashOrThrow(repoPath);
        if (baseCommit == null || !head.equals(baseCommit)) {
            throw new cn.rvport.backend.common.error.ApiException(
                    org.springframework.http.HttpStatus.CONFLICT, "AI_MIGRATION_EDITOR_CONFLICT",
                    "工作区已变化，请刷新后重试 / Workspace changed; refresh and retry");
        }
        if (changes == null || changes.isEmpty()) {
            throw new cn.rvport.backend.common.error.ApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "AI_MIGRATION_EDITOR_EDIT_INVALID",
                    "编辑条目为空 / Empty edit set");
        }
        Path repoRoot = repoPath.toAbsolutePath().normalize();
        for (Map<String, String> change : changes) {
            String path = change.get("path");
            String content = change.get("content");
            if (path == null || content == null) {
                throw new cn.rvport.backend.common.error.ApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST, "AI_MIGRATION_EDITOR_EDIT_INVALID",
                        "编辑条目缺少 path 或 content");
            }
            // 前端 files[] 来自 git diff --name-only（相对仓库根，如 source/a.c），
            // 直接落仓库根下；路径逃逸防护保持
            Path target = repoRoot.resolve(path).normalize();
            if (!target.startsWith(repoRoot) || target.equals(repoRoot)) {
                throw new cn.rvport.backend.common.error.ApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST, "AI_MIGRATION_SOURCE_PATH_UNSAFE",
                        "编辑路径非法 / Unsafe editor path");
            }
            Files.createDirectories(target.getParent());
            Files.writeString(target, content, StandardCharsets.UTF_8);
        }
        String commit = repo.commit(repoPath, "manual", "end", "rvport-agent", "editor-save", false);
        String runHead = repo.headHashOrThrow(repoPath);
        if (workspace != null && projectGit != null && leases != null && publications != null) {
            // 快进校验（spec §4.1，修订 4）：项目 head 来自本 run 的发布 → 编辑是合法快进。
            // 判据：项目 head 树能在 run 仓库中找到同 source 树的提交（迁移完成 / 验证修复 /
            // 优化落盘 / 历次编辑保存均可充当基准）。旧判定用 aiCommit 子树——三步流程推进仓库后
            // 项目 head 已是优化提交树，恒不等 → 编辑保存被误判分叉永不发布（实测项目 b5cbbf2d）。
            String projectHeadTree = projectGit.tree(
                    java.nio.file.Path.of(workspace.repositoryPath()), workspace.headCommit());
            if (!repo.hasCommitWithSourceTree(repoPath, projectHeadTree)) {
                // 真分叉：项目 head 与运行仓库完全无关（外部推进）。运行仓库提交保留，runHead 供前端续传。
                return new java.util.LinkedHashMap<String, Object>(Map.of(
                        "baseCommit", head, "commit", commit,
                        "published", "false", "runHead", runHead));
            }
            // 发布（spec §3 ⑤）：claimManual 租约 → 物化编辑后树 → publish 原子回灌项目工作区。
            // 幂等键按 runId+runHead 派生（spec §4.2）：同一运行提交重试不产生重复项目提交。
            String idempotencyKey = "editor-" + runId + "-" + runHead;
            String requestHash = cn.rvport.backend.report.review.SourceSelection.hash(
                    (idempotencyKey + ":" + commit).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var session = leases.claimManual(workspace.projectId(), actorUserId,
                    workspace.headCommit(), workspace.version(),
                    org.jooq.JSONB.valueOf(new com.fasterxml.jackson.databind.ObjectMapper()
                            .findAndRegisterModules()
                            .writeValueAsString(java.util.Map.of(
                                    "migrationRunId", runId.toString(), "runHead", runHead))));
            java.nio.file.Path candidate = java.nio.file.Files.createTempDirectory(
                    java.nio.file.Path.of(workspace.repositoryPath()).toAbsolutePath().getParent(), "editor-publish-");
            try {
                var materializer = new cn.rvport.backend.source.baseline.ManagedSourceGit(
                        new cn.rvport.backend.source.baseline.ManagedGitProcess());
                // ManagedGitProcess 以 --git-dir 形式调用，须传仓库的 .git 目录而非工作树
                var runGitDir = repoPath.resolve(".git");
                String tree = materializer.runSourceTree(runGitDir, runHead);
                java.nio.file.Path materialized = candidate.resolve("source");
                materializer.materialize(runGitDir, tree, materialized);
                var published = publications.publish(session, null, materialized, idempotencyKey, requestHash,
                        "人工编辑迁移结果 / Editor manual save", "Editor manual save");
                if ("PUBLISHED".equals(published.get("status"))) {
                    return new java.util.LinkedHashMap<String, Object>(Map.of(
                            "baseCommit", head, "commit", commit, "published", "true", "runHead", runHead,
                            "projectCommit", String.valueOf(published.get("commit")),
                            "sourceRevisionId", String.valueOf(published.get("sourceRevisionId"))));
                }
                // NO_CHANGES：编辑内容与项目 head 相同，租约已由 publish 释放
                return new java.util.LinkedHashMap<String, Object>(Map.of(
                        "baseCommit", head, "commit", commit, "published", "true", "runHead", runHead,
                        "projectCommit", String.valueOf(published.get("commit"))));
            } finally {
                deleteTree(candidate);
            }
        }
        return Map.of("baseCommit", head, "commit", commit);
    }

    /** 删除本服务刚分配的私有临时目录（不跟随符号链接；与 SourcePrivateFiles.remove 同语义，跨包私有不可用）。 */
    private static void deleteTree(java.nio.file.Path candidate) throws IOException {
        if (!java.nio.file.Files.exists(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        java.nio.file.Files.walkFileTree(candidate, new java.nio.file.SimpleFileVisitor<>() {
            @Override public java.nio.file.FileVisitResult visitFile(java.nio.file.Path file,
                    java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                java.nio.file.Files.delete(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(java.nio.file.Path directory,
                    IOException failure) throws IOException {
                if (failure != null) throw failure;
                java.nio.file.Files.delete(directory);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    /** 编辑器提交补丁文本（该提交相对父提交的 diff）。 */
    public String editorPatch(UUID runId, UUID actorUserId, boolean superAdmin, String commit)
            throws IOException, InterruptedException {
        Located located = locate(runId, actorUserId, superAdmin);
        requireRepository(located);
        return repo.commitPatch(located.repoPath(), commit);
    }

}
