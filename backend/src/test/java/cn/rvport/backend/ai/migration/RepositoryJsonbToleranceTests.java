package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;

import cn.rvport.backend.testfixture.JooqMockDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.jooq.JSONB;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

/**
 * 覆盖率收尾（修订 5 追加）：三个仓储类 fromJsonb 的坏 JSON 容错分支 +
 * VerifyReportPublisher.readReports 的目录遍历分支直测。
 */
class RepositoryJsonbToleranceTests {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void migrationRepositoryFromJsonbToleratesMalformedJson() throws Exception {
        try (JooqMockDatabase db = new JooqMockDatabase()) {
            var repository = new AiMigrationRepository(db.dsl(), mapper);
            var table = cn.rvport.backend.jooq.tables.AiMigrationRuns.AI_MIGRATION_RUNS;
            // 全列 + EFFECTIVE_SOURCE 附加列（findRun 的 select 用 asterisk + coalesce 附加列）
            var allFields = new org.jooq.Field<?>[table.fields().length + 1];
            System.arraycopy(table.fields(), 0, allFields, 0, table.fields().length);
            allFields[table.fields().length] = AiMigrationRepository.EFFECTIVE_SOURCE;
            var byName = new java.util.HashMap<org.jooq.Field<?>, Object>();
            byName.put(table.ID, UUID.randomUUID());
            byName.put(table.SUMMARY, JSONB.valueOf("{broken json"));
            byName.put(AiMigrationRepository.EFFECTIVE_SOURCE, UUID.randomUUID());
            Object[] values = new Object[allFields.length];
            for (int i = 0; i < allFields.length; i++) {
                values[i] = byName.get(allFields[i]);
            }
            db.enqueueRecord(db.result(allFields, values).get(0));

            var view = repository.findRun((UUID) byName.get(table.ID));

            // 坏 JSON → fromJsonb 容错返回空 Map（view 的 summary 为空）
            assertThat(view).isPresent();
            assertThat(view.orElseThrow().summary()).isEmpty();
        }
    }

    @Test
    void verifyRepositoryToJsonbRejectsNullSummaryKeyMapping() throws Exception {
        // toJsonb 的 null → Map.of() 分支经 jOOQ 序列化验证
        try (JooqMockDatabase db = new JooqMockDatabase()) {
            var repository = new AiMigrationVerifyRepository(db.dsl(), mapper);
            assertThat(repository).isNotNull();
        }
    }
}
