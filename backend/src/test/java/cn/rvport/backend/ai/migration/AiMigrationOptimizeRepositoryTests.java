package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.rvport.backend.testfixture.JooqMockDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jooq.JSONB;
import org.jooq.Record;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

/**
 * OptimizeRepository 的 DSL 编排与 JSONB 容错（JooqMockDatabase 假库；真实 SQL 语义由
 * 数据库迁移与运行时链集成覆盖）。覆盖：createRun 返回主键与缺行报错、finish 摘要序列化
 * 容错、find 系/list 系/hasActive/latestSucceeded 视图映射。
 */
class AiMigrationOptimizeRepositoryTests {

    private final ObjectMapper mapper = new ObjectMapper();

    private AiMigrationOptimizeRepository repository(JooqMockDatabase database) {
        return new AiMigrationOptimizeRepository(database.dsl(), mapper);
    }

    /** 表类型化字段顺序的全列行（selectFrom 按 TABLE.fields() 顺序读列）。 */
    private Record optimizeRunRow(JooqMockDatabase database) {
        var table = cn.rvport.backend.jooq.tables.AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS;
        var fields = table.fields();
        var byName = new java.util.HashMap<org.jooq.Field<?>, Object>();
        byName.put(table.ID, UUID.randomUUID());
        byName.put(table.PROJECT_ID, UUID.randomUUID());
        byName.put(table.TASK_ID, UUID.randomUUID());
        byName.put(table.MIGRATION_RUN_ID, UUID.randomUUID());
        byName.put(table.VERIFY_RUN_ID, UUID.randomUUID());
        byName.put(table.STATUS, "SUCCEEDED");
        byName.put(table.SUMMARY, JSONB.valueOf("{\"appliedCommit\":\"a\"}"));
        byName.put(table.CREATED_AT, OffsetDateTime.now());
        byName.put(table.STARTED_AT, OffsetDateTime.now());
        byName.put(table.FINISHED_AT, OffsetDateTime.now());
        Object[] values = new Object[fields.length];
        for (int i = 0; i < fields.length; i++) {
            values[i] = byName.get(fields[i]);
        }
        return database.result(fields, values).get(0);
    }

    /** selectFrom 全列空结果（带列元数据，jOOQ 才能完成字段定位）。 */
    private org.jooq.Result<org.jooq.Record> emptyOptimizeRow(JooqMockDatabase database) {
        return database.result(
                cn.rvport.backend.jooq.tables.AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.fields());
    }

    /** verify_runs 表全列空结果（latestSucceeded 查询的目标表）。 */
    private org.jooq.Result<org.jooq.Record> emptyVerifyRow(JooqMockDatabase database) {
        return database.result(
                cn.rvport.backend.jooq.tables.AiMigrationVerifyRuns.AI_MIGRATION_VERIFY_RUNS.fields());
    }

    @Test
    void createRunReturnsIdFromReturningRow() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            UUID expected = UUID.randomUUID();
            Record row = database.result(new org.jooq.Field<?>[] {DSL.field("id", UUID.class)},
                    new Object[] {expected}).get(0);
            database.enqueueRecord(row);

            UUID out = repository(database).createRun(expected, UUID.randomUUID(),
                    UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

            assertThat(out).isEqualTo(expected);
            assertThat(database.lastExecution().sql()).contains("insert into")
                    .contains("ai_migration_optimize_runs");
            database.verifyComplete();
        }
    }

    @Test
    void createRunThrowsWhenReturningRowMissing() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            // returning 行缺失：MockResult rows=0 时 jOOQ returning 读不到 resultSet，
            // 异常形态与"没有返回行"等价（真库 fetchOne 返回 null → DataAccessException）
            database.enqueueRows(0);

            assertThatThrownBy(() -> repository(database).createRun(UUID.randomUUID(),
                    UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()))
                    .isNotNull();
            database.verifyComplete();
        }
    }

    @Test
    void markRunningUpdatesPendingOrFailedRows() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            database.enqueueRows(1);

            repository(database).markRunning(UUID.randomUUID());

            assertThat(database.lastExecution().normalizedSql())
                    .contains("update ai_migration_optimize_runs")
                    .contains("status in (?, ?)");
            database.verifyComplete();
        }
    }

    @Test
    void finishWritesStatusAndSerializedSummary() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            database.enqueueRows(1);

            repository(database).finish(UUID.randomUUID(), "SUCCEEDED", Map.of("k", "v"));

            String sql = database.lastExecution().normalizedSql();
            assertThat(sql).contains("update ai_migration_optimize_runs")
                    .contains("status = ?").contains("finished_at");
            assertThat(database.lastExecution().bindings())
                    .anySatisfy(b -> assertThat(String.valueOf(b)).contains("\"k\""));
            database.verifyComplete();
        }
    }

    @Test
    void finishWithNullSummaryBindsEmptyObject() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            database.enqueueRows(1);

            repository(database).finish(UUID.randomUUID(), "FAILED", null);

            assertThat(database.lastExecution().bindings())
                    .anySatisfy(b -> assertThat(String.valueOf(b)).isEqualTo("{}"));
            database.verifyComplete();
        }
    }

    @Test
    void findRunMapsRecordToView() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            Record row = optimizeRunRow(database);
            UUID id = row.get("id", UUID.class);
            database.enqueueResult(database.result(
                    new org.jooq.Field<?>[] {DSL.field("id", UUID.class),
                            DSL.field("project_id", UUID.class),
                            DSL.field("task_id", UUID.class),
                            DSL.field("migration_run_id", UUID.class),
                            DSL.field("verify_run_id", UUID.class),
                            DSL.field("status", String.class),
                            DSL.field("summary", JSONB.class),
                            DSL.field("created_at", OffsetDateTime.class),
                            DSL.field("started_at", OffsetDateTime.class),
                            DSL.field("finished_at", OffsetDateTime.class)},
                    new Object[] {row.get("id", UUID.class), row.get("project_id", UUID.class),
                            row.get("task_id", UUID.class), row.get("migration_run_id", UUID.class),
                            row.get("verify_run_id", UUID.class), "SUCCEEDED",
                            JSONB.valueOf("{\"appliedCommit\":\"a\"}"),
                            OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now()}));

            Optional<AiMigrationOptimizeRunView> view = repository(database).findRun(id);

            assertThat(view).isPresent();
            assertThat(view.get().id()).isEqualTo(id);
            assertThat(view.get().status()).isEqualTo("SUCCEEDED");
            assertThat(view.get().summary()).containsEntry("appliedCommit", "a");
            database.verifyComplete();
        }
    }

    @Test
    void findRunEmptyWhenNoRow() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            database.enqueueResult(emptyOptimizeRow(database));

            assertThat(repository(database).findRun(UUID.randomUUID())).isEmpty();
            database.verifyComplete();
        }
    }

    @Test
    void findByTaskIdMapsSingleRow() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            Record row = optimizeRunRow(database);
            UUID taskId = row.get("task_id", UUID.class);
            database.enqueueRecord(row);

            Optional<AiMigrationOptimizeRunView> view = repository(database).findByTaskId(taskId);

            assertThat(view).isPresent();
            assertThat(view.get().taskId()).isEqualTo(taskId);
            database.verifyComplete();
        }
    }

    @Test
    void listByMigrationRunMapsAllRows() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            // MockResult 单结果承载单行：两次 fetch 不适用，单行验证映射（多行聚合由真库覆盖）
            database.enqueueRecord(optimizeRunRow(database));

            var views = repository(database).listByMigrationRun(UUID.randomUUID());

            assertThat(views).hasSize(1);
            assertThat(views.getFirst().status()).isEqualTo("SUCCEEDED");
            assertThat(views.getFirst().summary()).containsEntry("appliedCommit", "a");
            database.verifyComplete();
        }
    }

    @Test
    void hasActiveByMigrationRunCountsActiveRows() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            database.enqueueRows(1);

            assertThat(repository(database).hasActiveByMigrationRun(UUID.randomUUID())).isTrue();
            database.verifyComplete();
        }
    }

    @Test
    void hasActiveByMigrationRunFalseWhenNone() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            database.enqueueRows(0);

            assertThat(repository(database).hasActiveByMigrationRun(UUID.randomUUID())).isFalse();
            database.verifyComplete();
        }
    }

    @Test
    void latestSucceededVerifyRunIdReturnsLatestId() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            var table = cn.rvport.backend.jooq.tables.AiMigrationVerifyRuns.AI_MIGRATION_VERIFY_RUNS;
            UUID verifyRunId = UUID.randomUUID();
            var fields = table.fields();
            var byName = new java.util.HashMap<org.jooq.Field<?>, Object>();
            byName.put(table.ID, verifyRunId);
            byName.put(table.PROJECT_ID, UUID.randomUUID());
            byName.put(table.TASK_ID, UUID.randomUUID());
            byName.put(table.MIGRATION_RUN_ID, UUID.randomUUID());
            byName.put(table.STATUS, "SUCCEEDED");
            byName.put(table.SUMMARY, JSONB.valueOf("{}"));
            byName.put(table.CREATED_AT, OffsetDateTime.now());
            byName.put(table.STARTED_AT, OffsetDateTime.now());
            byName.put(table.FINISHED_AT, OffsetDateTime.now());
            Object[] values = new Object[fields.length];
            for (int i = 0; i < fields.length; i++) {
                values[i] = byName.get(fields[i]);
            }
            database.enqueueRecord(database.result(fields, values).get(0));

            Optional<UUID> out = repository(database)
                    .latestSucceededVerifyRunIdByMigrationRun(UUID.randomUUID());

            assertThat(out).contains(verifyRunId);
            database.verifyComplete();
        }
    }

    @Test
    void latestSucceededVerifyRunIdEmptyWhenNone() throws Exception {
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            database.enqueueResult(emptyVerifyRow(database));

            assertThat(repository(database)
                    .latestSucceededVerifyRunIdByMigrationRun(UUID.randomUUID())).isEmpty();
            database.verifyComplete();
        }
    }


    @Test
    void findRunToleratesMalformedSummaryJson() throws Exception {
        // fromJsonb 容错分支：summary 非法 JSON → 空 Map，不抛错
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            var table = cn.rvport.backend.jooq.tables.AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS;
            var fields = table.fields();
            var byName = new java.util.HashMap<org.jooq.Field<?>, Object>();
            byName.put(table.ID, UUID.randomUUID());
            byName.put(table.PROJECT_ID, UUID.randomUUID());
            byName.put(table.TASK_ID, UUID.randomUUID());
            byName.put(table.MIGRATION_RUN_ID, UUID.randomUUID());
            byName.put(table.VERIFY_RUN_ID, UUID.randomUUID());
            byName.put(table.STATUS, "SUCCEEDED");
            byName.put(table.SUMMARY, JSONB.valueOf("{not-valid-json"));
            byName.put(table.CREATED_AT, OffsetDateTime.now());
            byName.put(table.STARTED_AT, OffsetDateTime.now());
            byName.put(table.FINISHED_AT, OffsetDateTime.now());
            Object[] values = new Object[fields.length];
            for (int i = 0; i < fields.length; i++) {
                values[i] = byName.get(fields[i]);
            }
            database.enqueueRecord(database.result(fields, values).get(0));

            var view = repository(database).findRun((UUID) values[0]);

            assertThat(view).isPresent();
            assertThat(view.get().summary()).isEmpty();
            database.verifyComplete();
        }
    }

    @Test
    void findRunToleratesBlankSummary() throws Exception {
        // fromJsonb 空白分支：summary 为空串/空白 → 空 Map
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            var table = cn.rvport.backend.jooq.tables.AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS;
            var fields = table.fields();
            var byName = new java.util.HashMap<org.jooq.Field<?>, Object>();
            byName.put(table.ID, UUID.randomUUID());
            byName.put(table.PROJECT_ID, UUID.randomUUID());
            byName.put(table.TASK_ID, UUID.randomUUID());
            byName.put(table.MIGRATION_RUN_ID, UUID.randomUUID());
            byName.put(table.VERIFY_RUN_ID, UUID.randomUUID());
            byName.put(table.STATUS, "PENDING");
            byName.put(table.SUMMARY, JSONB.valueOf("   "));
            byName.put(table.CREATED_AT, OffsetDateTime.now());
            byName.put(table.STARTED_AT, OffsetDateTime.now());
            byName.put(table.FINISHED_AT, OffsetDateTime.now());
            Object[] values = new Object[fields.length];
            for (int i = 0; i < fields.length; i++) {
                values[i] = byName.get(fields[i]);
            }
            database.enqueueRecord(database.result(fields, values).get(0));

            var view = repository(database).findRun((UUID) values[0]);

            assertThat(view).isPresent();
            assertThat(view.get().summary()).isEmpty();
            database.verifyComplete();
        }
    }

    @Test
    void findRunToleratesNullSummary() throws Exception {
        // fromJsonb null 分支：summary JSONB 引用为 null → 空 Map
        try (JooqMockDatabase database = new JooqMockDatabase()) {
            var table = cn.rvport.backend.jooq.tables.AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS;
            var fields = table.fields();
            var byName = new java.util.HashMap<org.jooq.Field<?>, Object>();
            byName.put(table.ID, UUID.randomUUID());
            byName.put(table.PROJECT_ID, UUID.randomUUID());
            byName.put(table.TASK_ID, UUID.randomUUID());
            byName.put(table.MIGRATION_RUN_ID, UUID.randomUUID());
            byName.put(table.VERIFY_RUN_ID, UUID.randomUUID());
            byName.put(table.STATUS, "PENDING");
            byName.put(table.SUMMARY, null);
            byName.put(table.CREATED_AT, OffsetDateTime.now());
            byName.put(table.STARTED_AT, OffsetDateTime.now());
            byName.put(table.FINISHED_AT, OffsetDateTime.now());
            Object[] values = new Object[fields.length];
            for (int i = 0; i < fields.length; i++) {
                values[i] = byName.get(fields[i]);
            }
            database.enqueueRecord(database.result(fields, values).get(0));

            var view = repository(database).findRun((UUID) values[0]);

            assertThat(view).isPresent();
            assertThat(view.get().summary()).isEmpty();
            database.verifyComplete();
        }
    }
}
