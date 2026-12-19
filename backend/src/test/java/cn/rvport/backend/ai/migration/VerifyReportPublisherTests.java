package cn.rvport.backend.ai.migration;

import cn.rvport.backend.source.baseline.ManagedSourceGit;
import cn.rvport.backend.source.baseline.ManagedGitProcess;
import cn.rvport.backend.source.baseline.SourceLeaseService;
import cn.rvport.backend.source.baseline.SourcePublicationService;
import cn.rvport.backend.source.baseline.SourceRepairRepository;
import cn.rvport.backend.source.baseline.SourceRepairSession;
import cn.rvport.backend.source.baseline.SourceWorkspace;
import cn.rvport.backend.source.baseline.SourceWorkspaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.util.concurrent.atomic.AtomicReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证报告发布（修订 5）：验证成功收尾后把 output/verify/test/&lt;目标&gt;/{report.md,coverage.txt}
 * 覆盖更新进项目源码树 docs/verification/&lt;目标&gt;/ 并经 MANUAL_REPAIR 租约 + publish 原子回灌。
 * 分叉（项目 head 与 run 仓库无关）→ 降级 SKIPPED，不影响验证结论。
 */
class VerifyReportPublisherTests {

    @TempDir
    Path tempDir;

    private final SourceWorkspaceRepository workspaces = mock(SourceWorkspaceRepository.class);
    private final ManagedSourceGit projectGit = new ManagedSourceGit(new ManagedGitProcess());
    private final SourceLeaseService leases = mock(SourceLeaseService.class);
    private final SourcePublicationService publications = mock(SourcePublicationService.class);

    private final MigrationRepoService repo = new MigrationRepoService(new MigrationRepoService.ProcessGitCli());
    private final UUID projectId = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final UUID verifyTaskId = UUID.randomUUID();
    private Path runRepo;
    private Path projectRepo;
    private String projectBaseline;
    private SourceWorkspace workspace;
    private VerifyReportPublisher publisher;

    @BeforeEach
    void setUp() throws Exception {
        // run 仓库：迁移完成形态（baseline + agent-finish）
        runRepo = Files.createDirectories(tempDir.resolve("runs").resolve(UUID.randomUUID().toString()));
        repo.initialize(runRepo);
        Files.createDirectories(runRepo.resolve("baseline"));
        Files.createDirectories(runRepo.resolve("input"));
        Files.createDirectories(runRepo.resolve("source"));
        Files.writeString(runRepo.resolve("baseline/a.c"), "original\n");
        Files.writeString(runRepo.resolve("input/items.json"), "{}\n");
        Files.writeString(runRepo.resolve("source/a.c"), "migrated\n");
        repo.commit(runRepo, "manual", "init", "rvport-init", "first-init", false);
        repo.commit(runRepo, "ai", "end", "rvport-agent", "agent-finish", true);

        // 项目仓库：head 树与 run 仓库 agent-finish 的 source 子树一致（快进通过形态）
        projectRepo = tempDir.resolve("project").resolve("repository.git");
        projectGit.initialize(projectRepo);
        Path importSource = Files.createTempDirectory(tempDir, "import-");
        Files.createDirectories(importSource.resolve("source"));
        Files.writeString(importSource.resolve("source/a.c"), "migrated\n");
        projectBaseline = projectGit.prepare(projectRepo, importSource.resolve("source"), null,
                "初始源码基线").commit();
        workspace = new SourceWorkspace(projectId, "ARCHIVE", projectBaseline, projectBaseline, projectBaseline,
                UUID.randomUUID(), UUID.randomUUID(), SourceWorkspace.State.READY, 2, 1, 1,
                projectRepo.toString());
        when(workspaces.find(projectId)).thenReturn(Optional.of(workspace));

        publisher = new VerifyReportPublisher(workspaces, repo, projectGit, leases, publications,
                org.mockito.Mockito.mock(AiMigrationVerifyRepository.class),
                org.mockito.Mockito.mock(AiMigrationWorkspaceGateway.class),
                org.mockito.Mockito.mock(cn.rvport.backend.project.ProjectAccessService.class));
    }

    /** 验证产物目录：一个目标（crc32），含 report.md + coverage.txt。 */
    private Path writeVerifyOutput() throws Exception {
        Path testDir = Files.createDirectories(runRepo.resolve("output").resolve("verify")
                .resolve("test").resolve("crc32"));
        Files.writeString(testDir.resolve("report.md"), "# crc32 验证报告\n全部通过。\n");
        Files.writeString(testDir.resolve("coverage.txt"), "行覆盖 100%\n");
        return testDir.getParent();
    }

    @Test
    void publishesReportsIntoDocsVerificationAndReturnsPublished() throws Exception {
        Path testDir = writeVerifyOutput();
        var session = new SourceRepairSession(UUID.randomUUID(), projectId, actor, null, null,
                cn.rvport.backend.source.baseline.SourceRepairSession.Kind.MANUAL_REPAIR,
                projectBaseline, 2, 1,
                cn.rvport.backend.source.baseline.SourceRepairSession.Status.ACTIVE,
                OffsetDateTime.now().plusMinutes(15), tempDir.resolve("candidate").toString());
        when(leases.claimManual(eq(projectId), eq(actor), eq(projectBaseline), eq(1L), any()))
                .thenReturn(session);
        AtomicReference<String> publishedReport = new AtomicReference<>();
        AtomicReference<String> publishedCoverage = new AtomicReference<>();
        when(publications.publish(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            // 物化树在 service finally 中被清理：内容断言必须在删除前快照（对齐 FixServiceTests）
            publishedReport.set(Files.readString(
                    ((Path) call.getArgument(2)).resolve("docs/verification/crc32/report.md")));
            publishedCoverage.set(Files.readString(
                    ((Path) call.getArgument(2)).resolve("docs/verification/crc32/coverage.txt")));
            return Map.of("status", "PUBLISHED", "commit", "e".repeat(40),
                    "sourceRevisionId", UUID.randomUUID().toString());
        });

        Map<String, Object> result = publisher.publishReports(projectId, actor, verifyTaskId,
                runRepo, testDir, "abc12345");

        assertThat(result.get("status")).isEqualTo("PUBLISHED");
        assertThat(result.get("projectCommit")).isEqualTo("e".repeat(40));
        assertThat(publishedReport.get()).contains("crc32 验证报告");
        assertThat(publishedCoverage.get()).contains("行覆盖 100%");
        // run 仓库 source/docs/ 下同样落一份（下次 optimize 覆盖发布时保留）
        assertThat(Files.readString(runRepo.resolve("source/docs/verification/crc32/report.md")))
                .contains("crc32 验证报告");
    }

    @Test
    void secondRunOverwritesSameTargetDocs() throws Exception {
        writeVerifyOutput();
        var session = new SourceRepairSession(UUID.randomUUID(), projectId, actor, null, null,
                cn.rvport.backend.source.baseline.SourceRepairSession.Kind.MANUAL_REPAIR,
                projectBaseline, 2, 1,
                cn.rvport.backend.source.baseline.SourceRepairSession.Status.ACTIVE,
                OffsetDateTime.now().plusMinutes(15), tempDir.resolve("candidate").toString());
        when(leases.claimManual(eq(projectId), eq(actor), eq(projectBaseline), eq(1L), any()))
                .thenReturn(session);
        when(publications.publish(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Map.of("status", "PUBLISHED", "commit", "f".repeat(40),
                        "sourceRevisionId", UUID.randomUUID().toString()));

        publisher.publishReports(projectId, actor, verifyTaskId, runRepo,
                runRepo.resolve("output/verify/test"), "abc12345");
        // 第二轮：同一目标内容更新 → 同一路径覆盖
        Files.writeString(runRepo.resolve("output/verify/test/crc32/report.md"), "# crc32 验证报告 v2\n");
        publisher.publishReports(projectId, actor, verifyTaskId, runRepo,
                runRepo.resolve("output/verify/test"), "def67890");

        assertThat(Files.readString(runRepo.resolve("source/docs/verification/crc32/report.md")))
                .contains("v2");
    }

    @Test
    void divergedProjectHeadDegradesToSkippedWithoutPublish() throws Exception {
        // 项目 head 树与 run 仓库任何提交都无关（外部推进）→ SKIPPED，不领租约不发布
        Path importSource = Files.createTempDirectory(tempDir, "diverged-");
        Files.createDirectories(importSource.resolve("source"));
        Files.writeString(importSource.resolve("source/a.c"), "externally pushed\n");
        String diverged = projectGit.prepare(projectRepo, importSource.resolve("source"), projectBaseline,
                "外部推进").commit();
        when(workspaces.find(projectId)).thenReturn(Optional.of(new SourceWorkspace(
                projectId, "ARCHIVE", projectBaseline, projectBaseline, diverged,
                UUID.randomUUID(), UUID.randomUUID(), SourceWorkspace.State.BASELINE_PENDING, 3, 1, 1,
                projectRepo.toString())));

        Map<String, Object> result = publisher.publishReports(projectId, actor, verifyTaskId,
                runRepo, runRepo.resolve("output/verify/test"), "abc12345");

        assertThat(result.get("status")).isEqualTo("SKIPPED");
        verify(leases, never()).claimManual(any(), any(), any(), anyLong(), any());
        verify(publications, never()).publish(any(), any(), any(), any(), any(), any(), any());
        // run 仓库不留报告残影（分叉时不污染下次发布的基线）
        assertThat(Files.exists(runRepo.resolve("source/docs/verification"))).isFalse();
    }

    @Test
    void missingTestDirReturnsSkippedQuietly() throws Exception {
        // 无产物目录（reportSkipped 场景）→ SKIPPED 静默返回
        Map<String, Object> result = publisher.publishReports(projectId, actor, verifyTaskId,
                runRepo, runRepo.resolve("output/verify/none"), "abc12345");
        assertThat(result.get("status")).isEqualTo("SKIPPED");
    }

    @Test
    void onlyReportAndCoverageAreCopied() throws Exception {
        Path testDir = writeVerifyOutput();
        // 噪声文件（run.log/build.log/expected.out）不入源码
        Files.writeString(testDir.resolve("crc32/run.log"), "noise\n");
        Files.writeString(testDir.resolve("crc32/build.log"), "noise\n");
        var session = new SourceRepairSession(UUID.randomUUID(), projectId, actor, null, null,
                cn.rvport.backend.source.baseline.SourceRepairSession.Kind.MANUAL_REPAIR,
                projectBaseline, 2, 1,
                cn.rvport.backend.source.baseline.SourceRepairSession.Status.ACTIVE,
                OffsetDateTime.now().plusMinutes(15), tempDir.resolve("candidate").toString());
        when(leases.claimManual(eq(projectId), eq(actor), eq(projectBaseline), eq(1L), any()))
                .thenReturn(session);
        AtomicReference<String> copiedReport = new AtomicReference<>();
        AtomicReference<Boolean> copiedRunLog = new AtomicReference<>();
        when(publications.publish(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            Path materialized = call.getArgument(2);
            copiedReport.set(Files.readString(
                    materialized.resolve("docs/verification/crc32/report.md")));
            try (var paths = Files.walk(materialized)) {
                copiedRunLog.set(paths.anyMatch(p -> p.getFileName().toString().equals("run.log")));
            } catch (IOException walkFailure) {
                copiedRunLog.set(null);
            }
            return Map.of("status", "PUBLISHED", "commit", "g".repeat(40),
                    "sourceRevisionId", UUID.randomUUID().toString());
        });

        publisher.publishReports(projectId, actor, verifyTaskId, runRepo, testDir, "abc12345");

        assertThat(copiedReport.get()).contains("crc32 验证报告");
        assertThat(copiedRunLog.get()).as("run.log should not be materialized").isFalse();
    }


    @Test
    void emptyTestDirWithoutTargetsSkipsQuietly() throws Exception {
        // copied==0 分支：test/ 存在但无目标子目录
        Files.createDirectories(runRepo.resolve("output/verify/test"));
        Map<String, Object> result = publisher.publishReports(projectId, actor, verifyTaskId,
                runRepo, runRepo.resolve("output/verify/test"), "abc12345");
        assertThat(result.get("status")).isEqualTo("SKIPPED");
        verify(leases, never()).claimManual(any(), any(), any(), anyLong(), any());
    }

    @Test
    void targetWithoutReportOrCoverageSkipsThatTarget() throws Exception {
        // 目标目录存在但无 report.md/coverage.txt（copiedAny=false）→ 不计目标数 → SKIPPED
        Path emptyTarget = Files.createDirectories(runRepo.resolve("output/verify/test/no-files"));
        Files.writeString(emptyTarget.resolve("run.log"), "noise only");
        Map<String, Object> result = publisher.publishReports(projectId, actor, verifyTaskId,
                runRepo, runRepo.resolve("output/verify/test"), "abc12345");
        assertThat(result.get("status")).isEqualTo("SKIPPED");
        verify(leases, never()).claimManual(any(), any(), any(), anyLong(), any());
    }

    @Test
    void publishNoChangesStillReportsPublishedWithoutCommit() throws Exception {
        // NO_CHANGES：报告内容与项目 head 一致（重复验证）→ status=PUBLISHED 无 projectCommit 推进
        writeVerifyOutput();
        var session = new SourceRepairSession(UUID.randomUUID(), projectId, actor, null, null,
                cn.rvport.backend.source.baseline.SourceRepairSession.Kind.MANUAL_REPAIR,
                projectBaseline, 2, 1,
                cn.rvport.backend.source.baseline.SourceRepairSession.Status.ACTIVE,
                OffsetDateTime.now().plusMinutes(15), tempDir.resolve("candidate-nc").toString());
        when(leases.claimManual(eq(projectId), eq(actor), eq(projectBaseline), eq(1L), any()))
                .thenReturn(session);
        var noChanges = new java.util.LinkedHashMap<String, Object>();
        noChanges.put("status", "NO_CHANGES");
        noChanges.put("commit", null);
        noChanges.put("sourceRevisionId", UUID.randomUUID().toString());
        when(publications.publish(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(noChanges);

        Map<String, Object> result = publisher.publishReports(projectId, actor, verifyTaskId,
                runRepo, runRepo.resolve("output/verify/test"), "abc12345");

        assertThat(result.get("status")).isEqualTo("PUBLISHED");
        assertThat(result).doesNotContainKey("reason");
        assertThat(result).doesNotContainKey("projectCommit");
    }

    @Test
    void readReportsListsTargetsSortedAndToleratesMissingFiles() throws Exception {
        // readReports 4 分支 + readOrNull 2 分支：目录存在排序、report 缺失 null、coverage 缺失 null、目录不存在空表
        Path docs = Files.createDirectories(runRepo.resolve("source/docs/verification"));
        Files.createDirectories(docs.resolve("ztarget"));
        Files.writeString(docs.resolve("ztarget/report.md"), "# z report\n");
        Files.createDirectories(docs.resolve("atarget"));
        Files.writeString(docs.resolve("atarget/coverage.txt"), "cov\n");

        var views = publisher.readReports(runRepo);

        assertThat(views).hasSize(2);
        assertThat(views.get(0).target()).isEqualTo("atarget");
        assertThat(views.get(0).report()).isNull();
        assertThat(views.get(0).coverage()).isEqualTo("cov\n");
        assertThat(views.get(1).target()).isEqualTo("ztarget");
        assertThat(views.get(1).report()).isEqualTo("# z report\n");
        assertThat(views.get(1).coverage()).isNull();
        // 目录不存在 → 空表
        assertThat(publisher.readReports(runRepo.resolve("nonexistent"))).isEmpty();
    }

    @Test
    void deleteTreeHandlesMissingAndNestedContent() throws Exception {
        // deleteTree 分支：不存在直接返回；存在（含嵌套）删除成功
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(publisher, "deleteTree",
                tempDir.resolve("does-not-exist"));
        Path nested = Files.createDirectories(tempDir.resolve("nested/deep"));
        Files.writeString(nested.resolve("f.txt"), "x");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(publisher, "deleteTree", nested);
        assertThat(Files.exists(nested)).isFalse();
    }

    @Test
    void publishReportsDegradesToFailedOnUnexpectedException() throws Exception {
        // publishReports catch 分支：workspaces.find 抛错 → FAILED
        when(workspaces.find(projectId)).thenThrow(new IllegalStateException("db down"));
        writeVerifyOutput();
        Map<String, Object> result = publisher.publishReports(projectId, actor, verifyTaskId,
                runRepo, runRepo.resolve("output/verify/test"), "abc12345");
        assertThat(result.get("status")).isEqualTo("FAILED");
        assertThat(String.valueOf(result.get("reason"))).contains("db down");
    }
}
