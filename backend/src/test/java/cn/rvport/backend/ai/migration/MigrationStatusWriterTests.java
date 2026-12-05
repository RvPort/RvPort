package cn.rvport.backend.ai.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;

/** 回写服务的 DSL 编排与 JSON 序列化容错（真实 SQL 语义由 MigrationStatusWriterDbTests 覆盖）。 */
class MigrationStatusWriterTests {

    @Test void writebackAndFailureSqlMatchBothIdentityChannels() {
        var db = mock(DSLContext.class);
        when(db.execute(anyString(), any(Object[].class))).thenReturn(1);
        var writer = new MigrationStatusWriter(db, new ObjectMapper());
        writer.writeStatuses(UUID.randomUUID(), UUID.randomUUID(),
                List.of(new MigrationStatusWriter.StatusEntry("uuid-1", "MIGRATED")));
        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(db).execute(captor.capture(), any(Object[].class));
        // 新通道 id::text 命中 UUID 覆写条目；旧通道 evidence.scannerFindingId 保留命中 legacy
        assertThat(captor.getValue()).contains("original_snapshot->'evidence'->>'scannerFindingId'=?");
        assertThat(captor.getValue()).contains("id::text=?");
        assertThat(captor.getValue()).doesNotContain("origin='MANUAL'");

        writer.resetToBaseline(UUID.randomUUID(), List.of("uuid-2"));
        verify(db, org.mockito.Mockito.times(2)).execute(captor.capture(), any(Object[].class));
        assertThat(captor.getValue()).contains("id::text=?");
    }

    @Test void stageRequiresVerifiedPublicationAndAnIdenticalDurableReceipt() {
        var db=mock(DSLContext.class);var writer=new MigrationStatusWriter(db,new ObjectMapper());
        UUID report=UUID.randomUUID(),run=UUID.randomUUID(),source=UUID.randomUUID();
        var publication=java.util.Map.<String,Object>of("operationId",UUID.randomUUID().toString(),"commit","a".repeat(40));
        var entries=List.of(new MigrationStatusWriter.StatusEntry("finding","MIGRATED"));
        assertThatThrownBy(()->writer.stage(report,run,0,publication,source,entries)).hasMessage("MIGRATION_RESULT_VERSION_INVALID");
        assertThatThrownBy(()->writer.stage(report,run,1,publication,source,List.of(new MigrationStatusWriter.StatusEntry("finding","UNKNOWN")))).hasMessage("MIGRATION_STATE_INVALID");
        var approved=mock(org.jooq.Record.class);when(approved.get(0,Boolean.class)).thenReturn(false);
        when(db.fetchOne(anyString(),any(Object[].class))).thenReturn(approved);
        assertThatThrownBy(()->writer.stage(report,run,1,publication,source,entries)).hasMessage("MIGRATION_PUBLICATION_REQUIRED");
        when(approved.get(0,Boolean.class)).thenReturn(true);
        for(Boolean receipt:java.util.Arrays.asList(null,false,true)) {
            when(approved.get("same",Boolean.class)).thenReturn(receipt);
            if(Boolean.TRUE.equals(receipt))writer.stage(report,run,1,publication,source,entries);
            else assertThatThrownBy(()->writer.stage(report,run,1,publication,source,entries)).hasMessage("MIGRATION_PROJECTION_CONFLICT");
        }
        when(db.fetchOne(anyString(),any(Object[].class))).thenReturn(approved,null);
        assertThatThrownBy(()->writer.stage(report,run,1,publication,source,entries)).hasMessage("MIGRATION_PROJECTION_CONFLICT");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"missing-report","missing-job","applied","superseded","invalid-json","empty","entries"})
    void projectionAppliesOnlyPendingCurrentVersionAndNeverRewritesManualReview(String scenario) {
        var db=mock(DSLContext.class);var writer=new MigrationStatusWriter(db,new ObjectMapper());
        UUID report=UUID.randomUUID(),run=UUID.randomUUID();
        var reportRow=mock(org.jooq.Record.class);when(reportRow.get(0,UUID.class)).thenReturn(UUID.randomUUID());
        var job=mock(org.jooq.Record.class);when(job.get("state",String.class)).thenReturn(scenario.equals("applied")?"APPLIED":"PENDING");
        String payload=scenario.equals("invalid-json")?"{":scenario.equals("entries")?
                "{\"entries\":[{\"itemId\":\"finding\",\"state\":\"MIGRATED\"}],\"publication\":{\"operationId\":\"op\",\"commit\":\"sha\"},\"inputSourceRevisionId\":\"source\"}":"{\"entries\":[]}";
        when(job.get("payload",org.jooq.JSONB.class)).thenReturn(org.jooq.JSONB.valueOf(payload));
        var newer=mock(org.jooq.Record.class);when(newer.get(0,Boolean.class)).thenReturn(scenario.equals("superseded"));
        when(db.fetchOne(anyString(),any(Object[].class))).thenReturn(scenario.equals("missing-report")?null:reportRow,
                scenario.equals("missing-job")?null:job,newer);
        if(scenario.startsWith("missing"))assertThatThrownBy(()->writer.apply(report,run,2)).hasMessage(scenario.equals("missing-report")?"MIGRATION_REPORT_MISSING":"MIGRATION_PROJECTION_MISSING");
        else if(scenario.equals("invalid-json"))assertThatThrownBy(()->writer.apply(report,run,2)).hasMessage("MIGRATION_PROJECTION_INVALID");
        else writer.apply(report,run,2);
        if(List.of("empty","entries").contains(scenario))verify(db).execute(org.mockito.ArgumentMatchers.contains("migration_projection_version=migration_projection_version+1"),any(Object[].class));
        else verify(db,org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.contains("migration_projection_version=migration_projection_version+1"),any(Object[].class));
        if(scenario.equals("entries"))verify(db).execute(org.mockito.ArgumentMatchers.contains("id::text=?"),any(Object[].class));
        verify(db,org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.contains("set review_state"),any(Object[].class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"missing","not-terminal","no-matching-items","changed"})
    void failedRunProjectionIsTerminalAndBumpsDraftOnlyForChangedItems(String scenario) {
        var db=mock(DSLContext.class);var writer=new MigrationStatusWriter(db,new ObjectMapper());UUID run=UUID.randomUUID();
        var row=mock(org.jooq.Record.class);when(row.get("project_id",UUID.class)).thenReturn(UUID.randomUUID());when(row.get("report_id",UUID.class)).thenReturn(UUID.randomUUID());
        var terminal=mock(org.jooq.Record.class);when(terminal.get(0,Boolean.class)).thenReturn(!scenario.equals("not-terminal"));
        when(db.fetchOne(anyString(),any(Object[].class))).thenReturn(scenario.equals("missing")?null:row,terminal);
        when(db.execute(org.mockito.ArgumentMatchers.contains("update report_review_items"),any(Object[].class))).thenReturn(scenario.equals("changed")?1:0);
        writer.applyFailure(run);
        verify(db,times(scenario.equals("changed")?1:0)).execute(org.mockito.ArgumentMatchers.contains("migration_projection_version=migration_projection_version+1"),any(Object[].class));
        verify(db,times(List.of("missing","not-terminal").contains(scenario)?0:1)).execute(org.mockito.ArgumentMatchers.contains("failureProjectionState"),any(Object[].class));
    }

    @Test void accumulatesUpdatedCountsPerEntryAndToleratesEmptyEntriesAndFailureDelegate() {
        var dsl = mock(DSLContext.class);
        when(dsl.execute(anyString(), any(Object[].class))).thenReturn(1);
        var writer = new MigrationStatusWriter(dsl, new ObjectMapper());
        var run = UUID.randomUUID();
        int updated = writer.writeStatuses(UUID.randomUUID(), run, List.of(
                new MigrationStatusWriter.StatusEntry("a", "MIGRATED"),
                new MigrationStatusWriter.StatusEntry("b", "MIGRATION_NO_WORK"),
                new MigrationStatusWriter.StatusEntry("c", "MIGRATION_FAILED")));
        assertThat(updated).isEqualTo(3);
        verify(dsl, times(3)).execute(anyString(), any(Object[].class));
        assertThat(writer.writeStatuses(UUID.randomUUID(), run, List.of())).isZero();
        assertThat(writer.writeFailed(UUID.randomUUID(), run, List.of("a", "b"))).isEqualTo(2);
        assertThat(writer.resetToBaseline(UUID.randomUUID(), List.of("a"))).isEqualTo(1);
    }

    @Test void serializationFailureThrowsStableErrorCodeAndNeverCommitsPartially() {
        var dsl = mock(DSLContext.class);
        var broken = mock(ObjectMapper.class);
        try {
            when(broken.writeValueAsString(any())).thenThrow(new com.fasterxml.jackson.core.JsonProcessingException("boom") { });
        } catch (Exception ignored) {
            // mock 打桩声明受检异常，仅声明不会真的抛出
        }
        var writer = new MigrationStatusWriter(dsl, broken);
        assertThatThrownBy(() -> writer.writeStatuses(UUID.randomUUID(), UUID.randomUUID(),
                List.of(new MigrationStatusWriter.StatusEntry("a", "MIGRATED"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MIGRATION_STATUS_JSON_INVALID");
        verify(dsl, times(0)).execute(anyString(), any(Object[].class));
    }
}
