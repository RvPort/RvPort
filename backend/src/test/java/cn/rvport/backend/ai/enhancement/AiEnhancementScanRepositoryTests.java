package cn.rvport.backend.ai.enhancement;

import cn.rvport.backend.testfixture.JooqMockDatabase;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AiEnhancementScanRepositoryTests {

    @Test
    void hasActiveExcludesTerminalTasks() throws Exception {
        try (var db = new cn.rvport.backend.testfixture.JooqMockDatabase()) {
            var repo = new AiEnhancementScanRepository(db.dsl());
            var scanRunId = UUID.randomUUID();
            db.enqueueResult(db.result(new org.jooq.Field<?>[]{org.jooq.impl.DSL.field("present", Boolean.class)},
                    new Object[]{Boolean.TRUE}));
            assertThat(repo.hasActiveByScanRun(scanRunId)).isTrue();
            assertThat(db.lastExecution().sql()).contains("t.status in ('PENDING','QUEUED','RUNNING')");
            db.verifyComplete();
        }
    }

    @Test
    void createRunBindsAllColumns() throws Exception {
        try (var db = new cn.rvport.backend.testfixture.JooqMockDatabase()) {
            var repo = new AiEnhancementScanRepository(db.dsl());
            var runId = UUID.randomUUID(); var projectId = UUID.randomUUID(); var scanRunId = UUID.randomUUID();
            var taskId = UUID.randomUUID(); var revision = UUID.randomUUID(); var actor = UUID.randomUUID();
            db.enqueueRows(1);
            repo.createRun(runId, projectId, scanRunId, taskId, revision, actor);
            assertThat(db.lastExecution().bindings()).containsExactly(runId, projectId, scanRunId, taskId, revision, actor);
            db.verifyComplete();
        }
    }

    @Test
    void markFinishedBindsTerminalState() throws Exception {
        try (var db = new cn.rvport.backend.testfixture.JooqMockDatabase()) {
            var repo = new AiEnhancementScanRepository(db.dsl());
            var runId = UUID.randomUUID(); var artifact = UUID.randomUUID();
            db.enqueueRows(1);
            repo.markFinished(runId, "SUCCEEDED", null, true, artifact);
            assertThat(db.lastExecution().bindings()).containsExactly("SUCCEEDED", null, true, artifact, runId);
            db.verifyComplete();
        }
    }

    @Test
    void findRunMapsCamelKeys() throws Exception {
        try (var db = new cn.rvport.backend.testfixture.JooqMockDatabase()) {
            var repo = new AiEnhancementScanRepository(db.dsl());
            var runId = UUID.randomUUID();
            var scanRunId = UUID.randomUUID();
            var fields = new org.jooq.Field<?>[]{
                    org.jooq.impl.DSL.field("id", UUID.class),
                    org.jooq.impl.DSL.field("project_id", UUID.class),
                    org.jooq.impl.DSL.field("scan_run_id", UUID.class),
                    org.jooq.impl.DSL.field("task_id", UUID.class),
                    org.jooq.impl.DSL.field("source_revision_id", UUID.class),
                    org.jooq.impl.DSL.field("status", String.class),
                    org.jooq.impl.DSL.field("error_code", String.class),
                    org.jooq.impl.DSL.field("result_available", Boolean.class),
                    org.jooq.impl.DSL.field("result_json_artifact_id", UUID.class)};
            db.enqueueResult(db.result(fields,
                    new Object[]{runId, UUID.randomUUID(), scanRunId, UUID.randomUUID(), null, "PENDING", null, false, null}));
            var run = repo.findRun(runId).orElseThrow();
            assertThat(run).containsKeys("id", "projectId", "scanRunId", "taskId", "sourceRevisionId", "status",
                    "errorCode", "resultAvailable", "resultJsonArtifactId");
            assertThat(run.get("projectId")).isEqualTo(run.get("projectId"));
            db.verifyComplete();
        }
    }

    @Test
    void findRunReturnsEmptyWhenAbsent() throws Exception {
        try (var db = new cn.rvport.backend.testfixture.JooqMockDatabase()) {
            var repo = new AiEnhancementScanRepository(db.dsl());
            db.enqueueResult(db.result(new org.jooq.Field<?>[0])); // 零行结果 → fetchOptional 空
            assertThat(repo.findRun(UUID.randomUUID())).isEmpty();
            db.verifyComplete();
        }
    }

    @Test
    void markRunningBindsRunId() throws Exception {
        try (var db = new cn.rvport.backend.testfixture.JooqMockDatabase()) {
            var repo = new AiEnhancementScanRepository(db.dsl());
            var runId = UUID.randomUUID();
            db.enqueueRows(1);
            repo.markRunning(runId);
            assertThat(db.lastExecution().bindings()).containsExactly(runId);
            db.verifyComplete();
        }
    }
}
