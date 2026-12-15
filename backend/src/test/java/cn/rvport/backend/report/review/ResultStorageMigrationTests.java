package cn.rvport.backend.report.review;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import cn.rvport.backend.kb.KbEvidenceRows;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.*;
import org.jooq.*;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;
import org.springframework.transaction.PlatformTransactionManager;

class ResultStorageMigrationTests {
    final ObjectMapper mapper=new ObjectMapper();
    final DSLContext db=mock(DSLContext.class);
    final ReviewWorkspaceRepository reviews=mock(ReviewWorkspaceRepository.class);
    final ResultStorageMigration service=new ResultStorageMigration(db,mock(PlatformTransactionManager.class),mapper,reviews);
    final UUID project=UUID.randomUUID(),source=UUID.randomUUID(),id=UUID.randomUUID(),
            version=UUID.randomUUID(),lease=UUID.randomUUID();
    final ResultStorageMigration.Job job=new ResultStorageMigration.Job(false,id,version,lease,"1",-1);
    final String raw="{\"id\":\"f\",\"occurrences\":[{\"id\":\"o\"}]}";

    void copy(String json,long n) throws Exception {
        Connection connection=mock(Connection.class);
        PGConnection pg=mock(PGConnection.class);
        CopyManager manager=mock(CopyManager.class);
        when(connection.unwrap(PGConnection.class)).thenReturn(pg);
        when(pg.getCopyAPI()).thenReturn(manager);
        when(manager.copyOut(contains("copy ("),any(OutputStream.class))).thenAnswer(invocation->{
            invocation.getArgument(1,OutputStream.class).write(json.getBytes(StandardCharsets.UTF_8));
            return n;
        });
        when(connection.prepareStatement(anyString())).thenAnswer(call->{
            var stmt=mock(PreparedStatement.class);
            List<Integer> rows=new ArrayList<>();
            doAnswer(inv->rows.add(1)).when(stmt).addBatch();
            when(stmt.executeBatch()).thenAnswer(inv->rows.stream().mapToInt(i->i).toArray());
            return stmt;
        });
        doAnswer(inv->{inv.getArgument(0,ConnectionRunnable.class).run(connection);return null;})
            .when(db).connection(any(ConnectionRunnable.class));
    }

    Record record(Object... fields) {
        var dsl=DSL.using(SQLDialect.POSTGRES);
        Map<String,Object> data=new LinkedHashMap<>();
        for(int i=0;i<fields.length;i+=2) data.put((String)fields[i],fields[i+1]);
        var row=dsl.newRecord(data.keySet().stream().map(DSL::field).toList());
        row.from(data);
        return row;
    }
    Result<Record> result(Record... rows) {
        var result=DSL.using(SQLDialect.POSTGRES).newResult(rows.length==0?new Field[0]:rows[0].fields());
        result.addAll(Arrays.asList(rows));
        return result;
    }
    void claim(String type) {
        when(db.fetchOptional(contains("skip locked"))).thenReturn(Optional.of(record("entity_type",type,"entity_id",id,
            "version_id",version,"lease_id",lease,"source_version","1","last_ordinal",-1L)));
    }
    Record finding(int occurrences) {
        return record("id",id,"project_id",project,"source_revision_id",source,"rule_id","f","severity","high",
            "category","api","title","title","description","text","file_path","a.c","line_start",1,"line_end",2,
            "symbol","foo","suggestion","fix","fingerprint","fp","source_stamp","1",
            "meta",JSONB.valueOf("{\"occurrenceCount\":"+occurrences+"}"));
    }

    @Test void claimsAndPublishesAfterCopyAndCountChecks() throws Exception {
        copy(raw,1);
        claim("SCAN");
        when(db.execute(anyString(),any(Object[].class))).thenReturn(1);
        when(db.fetch(contains("order by f.id"),any(Object[].class))).thenReturn(result(finding(1)),result());
        when(db.fetch(contains("kb_evidence_entities e"),any(Object[].class))).thenReturn(result());
        service.tick();
        verify(db).execute(contains("last_ordinal=?,migrated_count"),eq(0L),eq(1L),eq(version),eq(lease));
        verify(db).execute(contains("phase='DONE'"),eq(1L),eq(0L),eq(version),eq(lease));
        verify(db,never()).execute(contains("phase='FAILED'"),any(Object[].class));
    }

    @Test void rejectsLostLeaseCorruptRowsAndConditionalFinish() throws Exception {
        assertThatThrownBy(()->service.fence(job)).hasMessage("MIGRATION_LEASE_LOST");
        assertThatThrownBy(()->service.finish(job,1)).hasMessage("MIGRATION_LEASE_LOST");
        copy(raw,1);
        when(db.execute(anyString(),any(Object[].class))).thenReturn(1);
        assertThatThrownBy(()->service.move(job,finding(2),0)).hasMessage("LEGACY_OCCURRENCE_MISMATCH");
        when(db.execute(contains("legacy_sha256"),any(Object[].class))).thenReturn(0);
        assertThatThrownBy(()->service.move(job,finding(1),0)).hasMessage("LEGACY_ROW_CHANGED");
        verify(db,never()).execute(contains("last_ordinal=?,migrated_count"),any(Object[].class));
    }

    @Test void noWorkAndIsolatedRetry() {
        service.tick();
        verify(db,never()).execute(contains("lease_until"),any(Object[].class));
        claim("SCAN");
        service.tick();
        verify(db).execute(contains("phase='FAILED'"),eq("LEGACY_STORAGE_FAILED"),eq(version),eq(lease));
    }

    @Test void reportFreezesOnlyInUnchangedScope() throws Exception {
        var manifest=new ReportReviewManifest(project,source,"ctx",ReportMode.STANDARD,
            new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of()),
            new ReportSourceSnapshotService.Manifest(source,"digest",List.of(),null),List.of(),null,null);
        copy(mapper.writeValueAsString(manifest),1);
        claim("REPORT");
        when(db.execute(anyString(),any(Object[].class))).thenReturn(1);
        when(db.fetchSingle(contains("select project_id,source_revision_id"),any(Object[].class)))
            .thenReturn(record("project_id",project,"source_revision_id",source));
        when(db.fetch(contains("legacy_sha256"),any(Object[].class))).thenReturn(result());
        when(db.fetch(contains("not active for update"),any(Object[].class))).thenReturn(result(record("one",1)),result());
        service.tick();
        verify(reviews).lockProject(project);
        verify(db).execute(contains("phase='DONE'"),eq(0L),eq(-1L),eq(version),eq(lease));
        assertThatThrownBy(()->service.report(job)).hasMessage("LEGACY_REPORT_CHANGED");
    }

    @Test void copyValidatesEofAndMissingRecords() throws Exception {
        for (String data:List.of("null","{} true","{}")) {
            copy(data,data.equals("{}")?0:1);
            assertThatThrownBy(()->new LegacyResultStream(db,mapper).read(id,false,p->p.skipChildren()))
                .isInstanceOfAny(IOException.class,java.sql.SQLException.class);
        }
    }

    @Test void replacesOnlyMatchingLegacyEvidence() throws Exception {
        String input="{\"id\":\""+id+"\",\"evidence\":{\"finding\":"+raw+"},\"extra\":[null,42,true]}";
        var expected=new LegacyResultStream.Ref(version,"abc");
        for(boolean found:List.of(true,false)) try(var p=mapper.createParser(input);var bytes=new ByteArrayOutputStream();
            var g=mapper.createGenerator(bytes)) {
            p.nextToken();
            if(!found) {
                assertThatIOException().isThrownBy(()->LegacyResultStream.transcode(p,g,
                        Map.of(project+":"+KbEvidenceRows.hash(raw),expected),null,(owner,sha,file)->{
                    assertThat(owner).isEqualTo(id);
                    throw new IOException("missing");
                }));
                continue;
            }
            LegacyResultStream.transcode(p,g,Map.of(id+":"+KbEvidenceRows.hash(raw),expected),null,null);
            g.flush();
            var tree=mapper.readTree(bytes.toByteArray());
            assertThat(tree.at("/extra/1").asInt()).isEqualTo(42);
            assertThat(tree.at("/evidence/storageVersion").asText()).isEqualTo(version.toString());
            assertThat(tree.at("/evidence/finding").isMissingNode()).isTrue();
        }
    }

    @Test void freezesDistinctHistoricalEvidenceWithoutConsultingLatest(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var path=java.nio.file.Files.writeString(dir.resolve("original"),raw);
        copy(raw,1);
        when(db.execute(anyString(),any(Object[].class))).thenReturn(1);
        when(db.fetch(contains("kb_evidence_entities"),any(Object[].class))).thenReturn(result());
        String hash=KbEvidenceRows.hash(raw);
        assertThatIOException().isThrownBy(()->service.freezeEvidence(job,project,source,id,"different",path));
        var frozen=service.freezeEvidence(job,project,source,id,hash,path);
        assertThat(frozen.hash()).isEqualTo(hash);
        assertThat(frozen.version()).isNotEqualTo(version);
        when(db.fetchOptional(contains("frozen_report_id"),any(Object[].class))).thenReturn(Optional.of(record("one",1)));
        assertThat(service.freezeEvidence(job,project,source,id,hash,path)).isEqualTo(frozen);
        verify(db,times(1)).execute(contains("update kb_result_versions set state='PUBLISHED'"),any(Object[].class));
    }
}
