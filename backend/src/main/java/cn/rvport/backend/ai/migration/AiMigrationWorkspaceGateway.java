package cn.rvport.backend.ai.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 迁移运行工作区可用性判定（D6 路径 a：verify 复用迁移 run 仓库）。 */
@Component
public class AiMigrationWorkspaceGateway {
    private final cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties executorProperties;
    /** 组合注入（非接口）：迁移仓库 git 能力（aiCommitHash/headHashOrThrow）。 */
    private final MigrationRepoService migrationRepoService;
    private final ObjectMapper mapper;

    public AiMigrationWorkspaceGateway(
            cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties executorProperties) {
        this(executorProperties, new MigrationRepoService(), new ObjectMapper());
    }

    @Autowired
    public AiMigrationWorkspaceGateway(
            cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties executorProperties,
            MigrationRepoService migrationRepoService, ObjectMapper mapper) {
        this.executorProperties = executorProperties;
        this.migrationRepoService = migrationRepoService;
        this.mapper = mapper;
    }

    /** git 模式迁移 run 的持久仓库是否存在（backend 与 worker 共享 workspaceRoot 挂载）。 */
    public boolean gitRepoAvailable(UUID migrationRunId) {
        return Files.isDirectory(Path.of(executorProperties.workspaceRoot(), "runs", migrationRunId.toString(), ".git"));
    }

    public Path repoPath(UUID migrationRunId) {
        return Path.of(executorProperties.workspaceRoot(), "runs", migrationRunId.toString());
    }

    /** 迁移产物提交（ai-finish）是否存在于 run 仓库历史；git 失败（unborn 分支/非 git 布局/损坏）返回 false。 */
    public boolean migrationArtifactCommitExists(UUID migrationRunId) {
        try {
            String hash = migrationRepoService.aiCommitHash(repoPath(migrationRunId));
            return hash != null && !hash.isBlank();
        } catch (IOException | RuntimeException failure) {
            // ProcessGitCli 对非零退出（无提交的空仓库 git log 退出 128）抛 IllegalStateException——
            // 与 IOException 同视：读不出历史即无产物提交。
            return false;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** migration_result.json 的条目状态清单；文件缺失/解析失败返回 null（旧 run 兼容，调用侧放行）。 */
    public List<String> readMigrationEntryStatuses(UUID migrationRunId) {
        Path resultFile = repoPath(migrationRunId).resolve("output").resolve("migration_result.json");
        if (!Files.isRegularFile(resultFile)) {
            return null;
        }
        try {
            JsonNode entries = mapper.readTree(resultFile.toFile()).path("entries");
            if (!entries.isArray() || entries.isEmpty()) {
                return null;
            }
            List<String> statuses = new ArrayList<>();
            for (JsonNode entry : entries) {
                statuses.add(entry.path("status").asText(null));
            }
            return statuses;
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    /** run 仓库 HEAD 指纹；git 失败（unborn 分支/损坏）返回 null，不阻塞发起链。 */
    public String headHash(UUID migrationRunId) {
        try {
            return migrationRepoService.headHashOrThrow(repoPath(migrationRunId));
        } catch (IOException | RuntimeException failure) {
            return null;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * 修复提交提取（修订 1 切片 2）：verify run 仓库内 verifiedHead..HEAD 区间的修复改动。
     *
     * <p>verifiedHead 是发起验证时的 run 仓库 HEAD（Task 1 写入 run summary）；pi 修复通道在
     * 容器内提交的修复即该基线之后的新提交。不解析 reflow.files 做文件级过滤——区间内全部
     * 新提交即修复内容，语义精确且免文件匹配漂移。
     *
     * <p>无基线（旧 run 无 verifiedHead 键）或 HEAD 未前进（agent 改了没提交/无改动）返回
     * hasFixes=false，后四项（baseRef/headRef/reason/files/patch）为 null。
     */
    public AiMigrationVerifyFixService.FixDiffView reflowFixPatch(AiMigrationVerifyRunView run) {
        try {
            return extractFix(run);
        } catch (IOException | RuntimeException failure) {
            // ProcessGitCli 对非零退出抛 IllegalStateException（仓库损坏/基线不可达）——
            // 读不出修复区间即无修复可预览，与发起链 migrationArtifactCommitExists 同口径 fail-open。
            return AiMigrationVerifyFixService.FixDiffView.noFixes();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return AiMigrationVerifyFixService.FixDiffView.noFixes();
        }
    }

    /**
     * 发布资格专用提取（Task 3 交接约束①）：与 {@link #reflowFixPatch} 同一提取核心，但
     * <b>不继承 fail-open</b>——仓库损坏/基线不可达显式抛 409 AI_MIGRATION_VERIFY_FIX_UNAVAILABLE，
     * 绝不静默折算为"无修复"放行或拒绝。
     */
    public AiMigrationVerifyFixService.FixDiffView requireFixPatch(AiMigrationVerifyRunView run) {
        try {
            return extractFix(run);
        } catch (IOException | RuntimeException | InterruptedException failure) {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new cn.rvport.backend.common.error.ApiException(
                    org.springframework.http.HttpStatus.CONFLICT, "AI_MIGRATION_VERIFY_FIX_UNAVAILABLE",
                    "修复区间读取失败（运行仓库不可用）/ Fix extraction failed; the run repository is unavailable");
        }
    }

    /**
     * 共享提取核心：git 失败原样上抛（预览侧 fail-open、发布侧显式报错由包装层裁定）；
     * verifiedHead 入 git 前统一 {@code requireSafeRef}（Task 3 交接约束②）。
     */
    private AiMigrationVerifyFixService.FixDiffView extractFix(AiMigrationVerifyRunView run)
            throws IOException, InterruptedException {
        Object raw = run.summary() == null ? null : run.summary().get("verifiedHead");
        String verifiedHead = raw == null ? "" : String.valueOf(raw).trim();
        // "null"：summary JSON 往返把 null 键序列化为字符串的防御（也统一覆盖 blank）
        if (verifiedHead.isEmpty() || "null".equals(verifiedHead)) {
            return AiMigrationVerifyFixService.FixDiffView.noFixes();
        }
        MigrationRepoService.requireSafeRef(verifiedHead);
        Path repo = repoPath(run.migrationRunId());
        // 区间终点优先取 verifyEndHead（验证 finish 时固化的仓库 HEAD，修订 3）：验证的修复
        // 区间不随后续阶段（如第③步优化）推进仓库而漂移——否则优化改动会被误判为验证修复。
        // 历史 run 无该键 → 回退当前 HEAD（旧行为）。
        Object endRaw = run.summary() == null ? null : run.summary().get("verifyEndHead");
        String verifyEndHead = endRaw == null ? "" : String.valueOf(endRaw).trim();
        String head;
        boolean fixedRange;
        if (verifyEndHead.isEmpty() || "null".equals(verifyEndHead)) {
            head = migrationRepoService.headHashOrThrow(repo);
            fixedRange = false;
        } else {
            MigrationRepoService.requireSafeRef(verifyEndHead);
            head = verifyEndHead;
            fixedRange = true;
        }
        if (head.equals(verifiedHead)) {
            return AiMigrationVerifyFixService.FixDiffView.noFixes();
        }
        List<String> files = fixedRange
                ? migrationRepoService.changedFilesBetween(repo, verifiedHead, verifyEndHead)
                : migrationRepoService.changedFiles(repo, verifiedHead);
        String patch = fixedRange
                ? migrationRepoService.rangePatchBetween(repo, verifiedHead, verifyEndHead)
                : migrationRepoService.rangePatch(repo, verifiedHead);
        if (files.isEmpty()) {
            return AiMigrationVerifyFixService.FixDiffView.noFixes();
        }
        Object reason = run.summary().get("failureReason");
        return new AiMigrationVerifyFixService.FixDiffView(true, verifiedHead, head,
                reason == null ? null : String.valueOf(reason), files, patch);
    }
}
