package cn.rvport.backend.ai.migration;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.project.ProjectAccessService;
import cn.rvport.backend.source.baseline.ManagedSourceGit;
import cn.rvport.backend.source.baseline.SourceLeaseService;
import cn.rvport.backend.source.baseline.SourcePublicationService;
import cn.rvport.backend.source.baseline.SourceRepairSession;
import cn.rvport.backend.source.baseline.SourceWorkspace;
import cn.rvport.backend.source.baseline.SourceWorkspaceRepository;
import cn.rvport.backend.task.TaskErrorCode;
import cn.rvport.backend.task.TaskService;
import cn.rvport.backend.task.TaskView;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.jooq.JSONB;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 构建验证修复通道（修订 1 切片 2）：读侧从 run 仓库提取 verifiedHead 之后的修复提交供面板
 * 预览；写侧 publishFix 把修复补丁应用到项目工作区 head（编辑器同构发布链——VERIFY_REPAIR
 * 租约 + patch-apply 物化 + publications.publish 原子回灌）。
 */
@Service
public class AiMigrationVerifyFixService {

    private static final com.fasterxml.jackson.databind.ObjectMapper IDENTITY_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private final AiMigrationWorkspaceGateway gateway;
    private final AiMigrationVerifyRepository verifyRepository;
    private final ProjectAccessService projectAccessService;
    private final TaskService taskService;
    private final SourceWorkspaceRepository workspaces;
    private final ManagedSourceGit projectGit;
    private final SourceLeaseService leases;
    private final SourcePublicationService publications;

    public AiMigrationVerifyFixService(
            AiMigrationWorkspaceGateway gateway,
            AiMigrationVerifyRepository verifyRepository,
            ProjectAccessService projectAccessService,
            TaskService taskService,
            SourceWorkspaceRepository workspaces,
            ManagedSourceGit projectGit,
            SourceLeaseService leases,
            SourcePublicationService publications) {
        this.gateway = gateway;
        this.verifyRepository = verifyRepository;
        this.projectAccessService = projectAccessService;
        this.taskService = taskService;
        this.workspaces = workspaces;
        this.projectGit = projectGit;
        this.leases = leases;
        this.publications = publications;
    }

    /**
     * 修复 diff 预览：verifyRunId 反查项目归属后走 requireProjectAccess（形态与
     * {@link AiMigrationService#getVerification} 一致——跨项目一律 404 不泄露存在性）。
     */
    public FixDiffView fixDiff(UUID verifyRunId, UUID actorUserId, boolean superAdmin) {
        AiMigrationVerifyRunView run = locate(verifyRunId, actorUserId, superAdmin);
        return gateway.reflowFixPatch(run);
    }

    /**
     * 发布验证修复到项目工作区（修订 1 切片 2 写侧，patch-apply 变体）：不物化 run HEAD 全树
     * （人工编辑后必然分叉），把 verifiedHead..HEAD 区间补丁应用到项目当前 head：
     * 物化项目 head 树 → {@code git apply --check} 预检（失败即 409 SOURCE_WORKSPACE_CHANGED，
     * 租约未领取）→ VERIFY_REPAIR 租约（task 溯源 verify 任务，actor=任务发起人）→ 实际 apply
     * → publications.publish 原子回灌（advanceHead CAS + source_commit_records origin=VERIFY_REPAIR）。
     *
     * <p>快进守卫语义：项目 head 在物化与租约领取之间变化会被 requireExpected 拒绝（409），
     * 领取后租约冻结 head 直至 publish 提交。幂等键 {@code verify-fix-{verifyRunId}-{headCommit}}：
     * 重复发布走补丁已应用识别——正向 --check 失败后做反向 --check（fix round 1），反向可套用即
     * 补丁内容已在项目 head 中，直接幂等成功返回（published=true + 既有 head），不领取租约。
     */
    public Map<String, Object> publishFix(UUID verifyRunId, UUID actorUserId, boolean superAdmin) throws IOException {
        AiMigrationVerifyRunView run = locate(verifyRunId, actorUserId, superAdmin);
        if (!"SUCCEEDED".equals(run.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "AI_MIGRATION_VERIFY_RUN_NOT_SUCCEEDED",
                    "仅已完成的构建验证可发布修复 / Only a succeeded verification run can publish fixes");
        }
        return publishFixInternal(run);
    }

    /**
     * 任务内自动发布（修订 2）：验证任务成功收尾时由 VerifyRuntime 调用，跳过 API 归属校验
     * （locate/actor 已由任务上下文保证）。语义与 publishFix 相同的发布链，但任何失败都降级为
     * 状态字段返回——发布是收尾增强动作，绝不推翻验证结论。
     *
     * @return status=PUBLISHED（published=true + projectCommit/sourceRevisionId）|
     *         NO_FIX（无修复区间，正常形态）| FAST_FORWARD_BLOCKED（分叉）| PUBLISH_FAILED（含 reason）
     */
    public Map<String, Object> autoPublishFix(UUID verifyRunId) {
        var result = new LinkedHashMap<String, Object>();
        try {
            AiMigrationVerifyRunView run = verifyRepository.findRun(verifyRunId)
                    .orElse(null);
            if (run == null || !"SUCCEEDED".equals(run.status()) || run.taskId() == null) {
                result.put("status", "NO_FIX");
                return result;
            }
            FixDiffView fix = gateway.requireFixPatch(run);
            if (!fix.hasFixes()) {
                result.put("status", "NO_FIX");
                return result;
            }
            Map<String, Object> published = publishFixInternal(run);
            result.putAll(published);
            result.put("status", "PUBLISHED");
            return result;
        } catch (IOException | RuntimeException publishFailure) {
            // 409 SOURCE_WORKSPACE_CHANGED（分叉）→ FAST_FORWARD_BLOCKED；其余降级 PUBLISH_FAILED
            boolean diverged = publishFailure instanceof ApiException api
                    && "SOURCE_WORKSPACE_CHANGED".equals(api.code());
            result.put("status", diverged ? "FAST_FORWARD_BLOCKED" : "PUBLISH_FAILED");
            result.put("reason", publishFailure.getMessage());
            return result;
        }
    }

    /** 发布链主体（API 与任务内自动发布共用）：调用方保证 run 归属与状态。 */
    private Map<String, Object> publishFixInternal(AiMigrationVerifyRunView run) throws IOException {
        UUID verifyRunId = run.id();
        if (run.taskId() == null) {
            // 防御：verify run 均带任务引用（FK），缺引用无法登记溯源租约
            throw new ApiException(HttpStatus.CONFLICT, "AI_MIGRATION_VERIFY_RUN_NOT_SUCCEEDED",
                    "构建验证缺少任务引用 / Verification run has no task reference");
        }
        // 发布资格判定不继承 fixDiff 的 fail-open：仓库损坏在此显式 409（Task 3 交接约束①）
        FixDiffView fix = gateway.requireFixPatch(run);
        if (!fix.hasFixes()) {
            throw new ApiException(HttpStatus.CONFLICT, TaskErrorCode.AI_MIGRATION_VERIFY_NO_FIX_TO_PUBLISH,
                    "该验证没有可发布的修复 / No fix to publish for this verification");
        }
        SourceWorkspace workspace = workspaces.find(run.projectId())
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "SOURCE_WORKSPACE_UNINITIALIZED",
                        "项目源码工作区未初始化 / Project source workspace not initialized"));
        UUID taskCreator = taskService.getInternal(run.taskId()).createdBy();
        String idempotencyKey = "verify-fix-" + verifyRunId + "-" + workspace.headCommit();
        String requestHash = cn.rvport.backend.report.review.SourceSelection.hash(
                (idempotencyKey + ":" + fix.headRef()).getBytes(StandardCharsets.UTF_8));
        Path repository = Path.of(workspace.repositoryPath());
        // 物化工作目录：与仓库同父目录的私有临时物（对齐 editor-publish 形态），finally 清理
        Path work = Files.createTempDirectory(repository.toAbsolutePath().getParent(), "verify-fix-");
        try {
            Path source = work.resolve("source");
            byte[] patch = fix.patch().getBytes(StandardCharsets.UTF_8);
            // 物化项目 head 树（bare 仓库对象读取；快进守卫的比对基准）
            String headTree = projectGit.tree(repository, workspace.headCommit());
            projectGit.materialize(repository, headTree, source);
            // 预检在租约领取之前：失败即 409 或幂等成功，不产生租约副作用
            if (!appliesClean(projectGit, work, patch)) {
                // 补丁已应用（反向 --check 命中）= 此前发布过且 head 未再推进 → 幂等成功，
                // 不重复提交也不领取租约；反之为真实分叉（人工先行推进）→ 409。
                if (projectGit.patchApplied(work, patch)) {
                    LinkedHashMap<String, Object> response = new LinkedHashMap<>();
                    response.put("published", Boolean.TRUE);
                    response.put("projectCommit", workspace.headCommit());
                    response.put("message",
                            "修复内容已存在于项目工作区，未重复提交 / Fix already present; no new commit created");
                    return response;
                }
                throw new ApiException(HttpStatus.CONFLICT, "SOURCE_WORKSPACE_CHANGED",
                        "项目工作区已变化，修复补丁不再适用 / Project workspace changed; the fix patch no longer applies");
            }
            SourceRepairSession session = leases.claimVerifyRepair(run.projectId(), taskCreator, run.taskId(),
                    workspace.headCommit(), workspace.version(), JSONB.valueOf(IDENTITY_MAPPER.writeValueAsString(
                            Map.of("verifyRunId", verifyRunId.toString(), "fixHead", fix.headRef()))));
            // 租约已冻结 head：实际应用补丁后经 publish 原子提交
            projectGit.applyPatch(work, patch, false);
            Map<String, Object> published = publications.publish(session, null, source, idempotencyKey, requestHash,
                    "AI 构建验证修复 / Verify reflow fix", "Verify reflow fix");
            if ("PUBLISHED".equals(published.get("status"))) {
                LinkedHashMap<String, Object> response = new LinkedHashMap<>();
                response.put("published", Boolean.TRUE);
                response.put("projectCommit", String.valueOf(published.get("commit")));
                response.put("sourceRevisionId", String.valueOf(published.get("sourceRevisionId")));
                return response;
            }
            // NO_CHANGES：补丁内容与项目 head 一致（并发下租约竞争窗口内的重复发布），租约已由 publish 释放
            LinkedHashMap<String, Object> response = new LinkedHashMap<>();
            response.put("published", Boolean.TRUE);
            response.put("projectCommit", String.valueOf(published.get("commit")));
            response.put("message", "修复内容与项目工作区一致，未产生新提交 / Fix already present; no new commit created");
            return response;
        } finally {
            deleteTree(work);
        }
    }

    /** 正向预检；失败转 409 由调用方按"已应用/真实分叉"分流（409 面不吞掉已应用形态）。 */
    private static boolean appliesClean(ManagedSourceGit git, Path work, byte[] patch) {
        try {
            git.applyPatch(work, patch, true);
            return true;
        } catch (ApiException failure) {
            if (!"SOURCE_WORKSPACE_CHANGED".equals(failure.code())) throw failure;
            return false;
        }
    }

    /** verifyRunId 反查项目归属后走 requireProjectAccess（跨项目一律 404，不泄露存在性）。 */
    private AiMigrationVerifyRunView locate(UUID verifyRunId, UUID actorUserId, boolean superAdmin) {
        AiMigrationVerifyRunView run = verifyRepository.findRun(verifyRunId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MIGRATION_VERIFY_RUN_NOT_FOUND",
                        "构建验证运行不存在 / Verification run not found"));
        projectAccessService.requireProjectAccess(run.projectId(), actorUserId, superAdmin);
        return run;
    }

    /** 删除本服务刚分配的私有临时目录（不跟随符号链接；与 SourcePrivateFiles.remove 同语义，跨包私有不可用）。 */
    private static void deleteTree(Path candidate) throws IOException {
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(candidate, new java.nio.file.SimpleFileVisitor<>() {
            @Override public java.nio.file.FileVisitResult visitFile(Path file,
                    java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(Path directory,
                    IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(directory);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * 修复 diff 视图：hasFixes=false 时后四项为 null（无修复/无基线/无新提交场景）。
     * reason 取 run summary 的 failureReason（执行失败原因），无则 null——前端兜底文案自拟。
     */
    public record FixDiffView(
            boolean hasFixes,
            String baseRef,
            String headRef,
            String reason,
            java.util.List<String> files,
            String patch) {

        /** 无修复形态（后四项全 null）的统一工厂。 */
        public static FixDiffView noFixes() {
            return new FixDiffView(false, null, null, null, null, null);
        }
    }
}
