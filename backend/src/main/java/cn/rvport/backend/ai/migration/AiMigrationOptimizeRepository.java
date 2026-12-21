package cn.rvport.backend.ai.migration;

import cn.rvport.backend.jooq.tables.AiMigrationOptimizeRuns;
import cn.rvport.backend.jooq.tables.AiMigrationVerifyRuns;
import cn.rvport.backend.jooq.tables.Tasks;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;
import org.springframework.stereotype.Repository;

@Repository
public class AiMigrationOptimizeRepository {

    private final DSLContext dsl;
    private final ObjectMapper mapper;

    public AiMigrationOptimizeRepository(DSLContext dsl, ObjectMapper mapper) {
        this.dsl = dsl;
        this.mapper = mapper;
    }

    /** 以调用方预先生成的 optimizeRunId 创建运行记录（optimizeRunId 先于任务创建生成并写入任务输入）。 */
    public UUID createRun(UUID optimizeRunId, UUID projectId, UUID migrationRunId, UUID verifyRunId, UUID taskId) {
        var record = dsl.insertInto(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS)
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.ID, optimizeRunId)
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.PROJECT_ID, projectId)
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.TASK_ID, taskId)
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.MIGRATION_RUN_ID, migrationRunId)
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.VERIFY_RUN_ID, verifyRunId)
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.STATUS, "PENDING")
                .returning(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.ID)
                .fetchOne();
        if (record == null) {
            throw new DataAccessException("AI_MIGRATION_OPTIMIZE_RUN_CREATE_FAILED");
        }
        return record.getId();
    }

    /** PENDING→RUNNING 首次启动；FAILED→RUNNING 重试复活（语义同 verify 链 markRunning）。 */
    public void markRunning(UUID optimizeRunId) {
        dsl.update(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS)
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.STATUS, "RUNNING")
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.STARTED_AT,
                        org.jooq.impl.DSL.currentOffsetDateTime())
                .where(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.ID.eq(optimizeRunId)
                        .and(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.STATUS.in("PENDING", "FAILED")))
                .execute();
    }

    public void finish(UUID optimizeRunId, String status, Map<String, Object> summary) {
        dsl.update(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS)
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.STATUS, status)
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.SUMMARY, toJsonb(summary))
                .set(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.FINISHED_AT,
                        org.jooq.impl.DSL.currentOffsetDateTime())
                .where(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.ID.eq(optimizeRunId)
                        .and(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.STATUS.eq("RUNNING")))
                .execute();
    }

    public Optional<AiMigrationOptimizeRunView> findRun(UUID optimizeRunId) {
        return dsl.selectFrom(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS)
                .where(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.ID.eq(optimizeRunId))
                .fetch()
                .stream().findFirst()
                .map(this::toView);
    }

    public Optional<AiMigrationOptimizeRunView> findByTaskId(UUID taskId) {
        return dsl.selectFrom(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS)
                .where(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.TASK_ID.eq(taskId))
                .fetch()
                .stream().findFirst()
                .map(this::toView);
    }

    public List<AiMigrationOptimizeRunView> listByMigrationRun(UUID migrationRunId) {
        return dsl.selectFrom(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS)
                .where(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.MIGRATION_RUN_ID.eq(migrationRunId))
                .orderBy(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.CREATED_AT.desc())
                .fetch()
                .map(this::toView);
    }

    /**
     * 同一迁移 run 是否已有进行中的优化（单飞行不变量，与 verify 链 hasActiveByMigrationRun 同构）。
     *
     * <p>OR 形态双向防并发：optimize run 处于 PENDING/RUNNING，或其关联任务仍活跃
     * （PENDING/QUEUED/RUNNING——含重投窗口），都判活跃拒绝重复发起。
     */
    public boolean hasActiveByMigrationRun(UUID migrationRunId) {
        return dsl.fetchCount(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS
                .join(Tasks.TASKS).on(Tasks.TASKS.ID.eq(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.TASK_ID))
                .where(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.MIGRATION_RUN_ID.eq(migrationRunId)
                        .and(AiMigrationOptimizeRuns.AI_MIGRATION_OPTIMIZE_RUNS.STATUS.in("PENDING", "RUNNING")
                                .or(Tasks.TASKS.STATUS.in("PENDING", "QUEUED", "RUNNING"))))) > 0;
    }

    /** 最新一次 SUCCEEDED 的验证运行（优化发起前置：正确性已收口）。 */
    public Optional<UUID> latestSucceededVerifyRunIdByMigrationRun(UUID migrationRunId) {
        return dsl.selectFrom(AiMigrationVerifyRuns.AI_MIGRATION_VERIFY_RUNS)
                .where(AiMigrationVerifyRuns.AI_MIGRATION_VERIFY_RUNS.MIGRATION_RUN_ID.eq(migrationRunId)
                        .and(AiMigrationVerifyRuns.AI_MIGRATION_VERIFY_RUNS.STATUS.eq("SUCCEEDED")))
                .orderBy(AiMigrationVerifyRuns.AI_MIGRATION_VERIFY_RUNS.CREATED_AT.desc())
                .limit(1)
                .fetchOptional()
                .map(cn.rvport.backend.jooq.tables.records.AiMigrationVerifyRunsRecord::getId);
    }

    private AiMigrationOptimizeRunView toView(cn.rvport.backend.jooq.tables.records.AiMigrationOptimizeRunsRecord record) {
        return new AiMigrationOptimizeRunView(
                record.getId(),
                record.getProjectId(),
                record.getTaskId(),
                record.getMigrationRunId(),
                record.getVerifyRunId(),
                record.getStatus(),
                fromJsonb(record.getSummary()),
                record.getCreatedAt(),
                record.getStartedAt(),
                record.getFinishedAt());
    }

    private org.jooq.JSONB toJsonb(Map<String, Object> summary) {
        try {
            return org.jooq.JSONB.jsonb(mapper.writeValueAsString(summary == null ? Map.of() : summary));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalArgumentException("AI_MIGRATION_OPTIMIZE_SUMMARY_INVALID", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> fromJsonb(org.jooq.JSONB value) {
        if (value == null || value.data() == null || value.data().isBlank()) {
            return Map.of();
        }
        try {
            return mapper.readValue(value.data(), Map.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return Map.of();
        }
    }
}
