package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.rvport.backend.jooq.tables.AiMigrationRuns;
import cn.rvport.backend.jooq.tables.KbScanRuns;
import cn.rvport.backend.testfixture.JooqMockDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;

class AiMigrationRepositoryTests {

    final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    final UUID project = UUID.randomUUID();
    final UUID scanRun = UUID.randomUUID();
    final UUID revision = UUID.randomUUID();
    final UUID taskId = UUID.randomUUID();
    final UUID profile = UUID.randomUUID();
    final UUID runtime = UUID.randomUUID();
    final UUID runId = UUID.randomUUID();

    @Test
    void createRunWritesRequiredColumnsAndReturnsGeneratedId() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var record = new cn.rvport.backend.jooq.tables.records.AiMigrationRunsRecord();
            record.setId(runId);
            db.enqueueRecord(record);
            var repository = new AiMigrationRepository(db.dsl(), mapper);

            UUID created = repository.createRun(project, scanRun, revision, taskId, profile, runtime);

            assertThat(created).isEqualTo(runId);
            var execution = db.lastExecution();
            assertThat(execution.normalizedSql()).contains("insert into", "ai_migration_runs");
            assertThat(execution.bindings()).contains(project, scanRun, taskId, profile, runtime, "PENDING");
            db.verifyComplete();
        }
    }

    @Test
    void createRunWithPregeneratedIdWritesThatId() throws Exception {
        // 任务创建需要先拿到运行 ID（写入任务输入），因此运行必须能以指定 ID 创建。
        try (var db = new JooqMockDatabase()) {
            var record = new cn.rvport.backend.jooq.tables.records.AiMigrationRunsRecord();
            record.setId(runId);
            db.enqueueRecord(record);
            var repository = new AiMigrationRepository(db.dsl(), mapper);

            UUID created = repository.createRun(runId, project, scanRun, revision, taskId, profile, runtime);

            assertThat(created).isEqualTo(runId);
            assertThat(db.lastExecution().bindings()).contains(runId);
            db.verifyComplete();
        }
    }

    @Test
    void statusTransitionsWriteCountsAndSummary() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repository = new AiMigrationRepository(db.dsl(), mapper);
            db.enqueueRows(1);
            repository.markRunning(runId);
            assertThat(db.lastExecution().normalizedSql()).contains("update", "ai_migration_runs");
            assertThat(db.lastExecution().bindings()).contains(runId, "PENDING", "RUNNING");

            db.enqueueRows(1);
            repository.finish(runId, "SUCCEEDED", 3, 2, 1, 0, Map.of("itemCount", 3));
            assertThat(db.lastExecution().normalizedSql()).contains("update", "ai_migration_runs", "finished_at");
            assertThat(db.lastExecution().bindings()).contains(runId, "RUNNING", "SUCCEEDED", 3, 2, 1, 0);
            db.verifyComplete();
        }
    }

    @Test
    void mapsRunViewsForSingleAndListQueries() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repository = new AiMigrationRepository(db.dsl(), mapper);
            var allFields = new org.jooq.Field<?>[AiMigrationRuns.AI_MIGRATION_RUNS.fields().length + 1];
            System.arraycopy(AiMigrationRuns.AI_MIGRATION_RUNS.fields(), 0, allFields, 0,
                    AiMigrationRuns.AI_MIGRATION_RUNS.fields().length);
            allFields[allFields.length - 1] = AiMigrationRepository.EFFECTIVE_SOURCE;
            var allValues = new Object[allFields.length];
            var byName = new java.util.HashMap<org.jooq.Field<?>, Object>();
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.ID, runId);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.PROJECT_ID, project);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.TASK_ID, taskId);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.SCAN_RUN_ID, scanRun);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.STATUS, "SUCCEEDED");
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.ITEM_COUNT, 3);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.DONE_COUNT, 2);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.FALSE_POSITIVE_COUNT, 1);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.PENDING_COUNT, 0);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.MODEL_PROFILE_ID, profile);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.AGENT_RUNTIME_ID, runtime);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.SUMMARY, JSONB.jsonb("{\"itemCount\":3}"));
            byName.put(AiMigrationRepository.EFFECTIVE_SOURCE, revision);
            for (int i = 0; i < allFields.length; i++) {
                allValues[i] = byName.get(allFields[i]);
            }
            db.enqueueResult(db.result(allFields, allValues));

            var found = repository.findRun(runId);
            assertThat(found).isPresent();
            var view = found.orElseThrow();
            assertThat(view.sourceRevisionId()).isEqualTo(revision);
            assertThat(view.status()).isEqualTo("SUCCEEDED");
            assertThat(view.itemCount()).isEqualTo(3);
            assertThat(view.doneCount()).isEqualTo(2);
            assertThat(view.falsePositiveCount()).isEqualTo(1);
            assertThat(view.summary()).containsEntry("itemCount", 3);

            db.enqueueResult(db.result(allFields, allValues));
            db.enqueueResult(db.result(new Field<?>[]{org.jooq.impl.DSL.count()}, new Object[]{1}));
            assertThat(repository.listRuns(project, 0, 20)).hasSize(1);
            assertThat(repository.countRuns(project)).isEqualTo(1L);
        }
    }

    @Test
    void mapsEmptyCountsAndEmptySummaryToDefaults() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repository = new AiMigrationRepository(db.dsl(), mapper);
            var fields = AiMigrationRuns.AI_MIGRATION_RUNS.fields();
            var byName = new java.util.HashMap<org.jooq.Field<?>, Object>();
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.ID, runId);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.PROJECT_ID, project);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.TASK_ID, taskId);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.SCAN_RUN_ID, scanRun);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.STATUS, "PENDING");
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.MODEL_PROFILE_ID, profile);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.AGENT_RUNTIME_ID, runtime);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.SUMMARY, JSONB.jsonb(""));
            var allFields = new org.jooq.Field<?>[fields.length + 1];
            System.arraycopy(fields, 0, allFields, 0, fields.length);
            allFields[fields.length] = AiMigrationRepository.EFFECTIVE_SOURCE;
            byName.put(AiMigrationRepository.EFFECTIVE_SOURCE, revision);
            var values = new Object[allFields.length];
            for (int i = 0; i < allFields.length; i++) {
                values[i] = byName.get(allFields[i]);
            }
            db.enqueueResult(db.result(allFields, values));

            var view = repository.findRun(runId).orElseThrow();
            assertThat(view.itemCount()).isZero();
            assertThat(view.doneCount()).isZero();
            assertThat(view.falsePositiveCount()).isZero();
            assertThat(view.pendingCount()).isZero();
            assertThat(view.summary()).isEmpty();
        }
    }

    @Test
    void toleratesSummarySerializationFailureAndInvalidSummary() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repository = new AiMigrationRepository(db.dsl(), mapper);
            var unserializable = Map.of("bad", new Object());
            assertThatThrownBy(() -> repository.finish(runId, "SUCCEEDED", 1, 1, 0, 0, unserializable))
                    .isInstanceOf(IllegalArgumentException.class);

            var fields = AiMigrationRuns.AI_MIGRATION_RUNS.fields();
            var byName = new java.util.HashMap<org.jooq.Field<?>, Object>();
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.ID, runId);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.PROJECT_ID, project);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.TASK_ID, taskId);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.SCAN_RUN_ID, scanRun);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.STATUS, "PENDING");
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.MODEL_PROFILE_ID, profile);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.AGENT_RUNTIME_ID, runtime);
            // SUMMARY 保持 null：覆盖 fromJsonb 的 null 分支
            var allFields = new org.jooq.Field<?>[fields.length + 1];
            System.arraycopy(fields, 0, allFields, 0, fields.length);
            allFields[fields.length] = AiMigrationRepository.EFFECTIVE_SOURCE;
            byName.put(AiMigrationRepository.EFFECTIVE_SOURCE, revision);
            var values = new Object[allFields.length];
            for (int i = 0; i < allFields.length; i++) {
                values[i] = byName.get(allFields[i]);
            }
            db.enqueueResult(db.result(allFields, values));
            assertThat(repository.findRun(runId).orElseThrow().summary()).isEmpty();

            db.enqueueRows(1);
            repository.finish(runId, "FAILED", 0, 0, 0, 0, null);
            assertThat(db.lastExecution().bindings()).contains(runId, "FAILED");
        }
    }

    @Test
    void returnsEmptyWhenFindRunHasNoResult() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repository = new AiMigrationRepository(db.dsl(), mapper);
            db.enqueueResult(db.result(AiMigrationRuns.AI_MIGRATION_RUNS.fields()));
            assertThat(repository.findRun(runId)).isEmpty();
            db.verifyComplete();
        }
    }

    @Test
    void mapsRunViewWhenQueryingByTaskId() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repository = new AiMigrationRepository(db.dsl(), mapper);
            var fields = AiMigrationRuns.AI_MIGRATION_RUNS.fields();
            var byName = new java.util.HashMap<org.jooq.Field<?>, Object>();
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.ID, runId);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.PROJECT_ID, project);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.TASK_ID, taskId);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.SCAN_RUN_ID, scanRun);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.STATUS, "RUNNING");
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.MODEL_PROFILE_ID, profile);
            byName.put(AiMigrationRuns.AI_MIGRATION_RUNS.AGENT_RUNTIME_ID, runtime);
            var allFields = new org.jooq.Field<?>[fields.length + 1];
            System.arraycopy(fields, 0, allFields, 0, fields.length);
            allFields[fields.length] = AiMigrationRepository.EFFECTIVE_SOURCE;
            byName.put(AiMigrationRepository.EFFECTIVE_SOURCE, revision);
            var values = new Object[allFields.length];
            for (int i = 0; i < allFields.length; i++) {
                values[i] = byName.get(allFields[i]);
            }
            db.enqueueResult(db.result(allFields, values));
            db.enqueueResult(db.result(allFields, values));
            assertThat(repository.findByTaskId(taskId)).isPresent();
            assertThat(repository.findByTaskId(taskId).orElseThrow().taskId()).isEqualTo(taskId);
        }
    }

    @Test
    void returnsEmptyWhenFindByTaskIdHasNoResult() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repository = new AiMigrationRepository(db.dsl(), mapper);
            db.enqueueResult(db.result(AiMigrationRuns.AI_MIGRATION_RUNS.fields()));
            assertThat(repository.findByTaskId(taskId)).isEmpty();
            db.verifyComplete();
        }
    }

    @Test
    void reportIdOfReturnsEmptyOnMissAndValueOnHit() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repository = new AiMigrationRepository(db.dsl(), mapper);
            UUID reportId = UUID.randomUUID();
            var field = org.jooq.impl.DSL.field("report_id", UUID.class);
            db.enqueueResult(db.result(new Field<?>[]{field}, new Object[][]{}));
            assertThat(repository.reportIdOf(runId)).isEmpty();
            db.enqueueResult(db.result(new Field<?>[]{field}, new Object[][]{{reportId}}));
            assertThat(repository.reportIdOf(runId)).contains(reportId);
            db.verifyComplete();
        }
    }

    @Test
    void reportItemsParseJsonbAndTolerateNonJsonb() throws Exception {
        try (var db = new JooqMockDatabase()) {
            var repository = new AiMigrationRepository(db.dsl(), mapper);
            UUID reportId = UUID.randomUUID();
            var field = org.jooq.impl.DSL.field("original_snapshot", org.jooq.JSONB.class);
            var good = org.jooq.JSONB.valueOf("{\"evidence\":{\"scannerFindingId\":\"f1\"},\"title\":\"t\"}");
            db.enqueueResult(db.result(new Field<?>[]{field}, new Object[][]{{good}, {org.jooq.JSONB.valueOf("null")}}));
            var items = repository.reportItemsFor(reportId);
            assertThat(items).hasSize(2);
            assertThat(items.get(0).get("originalSnapshot"))
                    .isEqualTo(Map.of("evidence", Map.of("scannerFindingId", "f1"), "title", "t"));
            assertThat(items.get(1)).containsEntry("originalSnapshot", null);
            // 非 JSONB 实例（如 String）：条目仍返回（原样透传不含 originalSnapshot 键）
            var plain = org.jooq.impl.DSL.field("original_snapshot", String.class);
            db.enqueueResult(db.result(new Field<?>[]{plain}, new Object[][]{{"not-jsonb"}}));
            assertThat(repository.reportItemsFor(reportId)).hasSize(1);
            // 回滚重算扫描全部 origin（MANUAL 条目也参与），条目 id 由 SQL 内嵌
            assertThat(db.lastExecution().sql()).doesNotContain("origin='SCANNER'");
            db.verifyComplete();
        }
    }

    @Test
    void viewFactoryDefaultsEmptyCountsAndEmptySummary() {
        var record = new cn.rvport.backend.jooq.tables.records.AiMigrationRunsRecord();
        record.setId(runId); record.setProjectId(project); record.setTaskId(taskId);
        record.setScanRunId(scanRun); record.setStatus("PENDING");
        var view = AiMigrationRunView.from(record, revision, null);
        assertThat(view.summary()).isEmpty();
        assertThat(view.itemCount()).isZero();
        assertThat(view.doneCount()).isZero();
        assertThat(view.falsePositiveCount()).isZero();
        assertThat(view.pendingCount()).isZero();
    }
}
