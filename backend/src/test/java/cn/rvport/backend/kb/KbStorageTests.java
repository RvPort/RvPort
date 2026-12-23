package cn.rvport.backend.kb;

import static org.assertj.core.api.Assertions.*;
import cn.rvport.backend.testfixture.JooqMockDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.jooq.Field;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

class KbStorageTests {
    final ObjectMapper mapper=new ObjectMapper();
    final UUID version=UUID.randomUUID(),id=UUID.randomUUID();
    final Field<?>[] properties=names("seq","section","local_id","configuration","parent","field_name","value_type","val");
    static Field<?>[] names(String... names) {
        return Arrays.stream(names).map(DSL::field).toArray(Field[]::new);
    }
    FindingView finding(Map<String,Object> evidence) {
        return new FindingView(id,id,id,id,"rule","c","high","text","description",null,null,null,
                "symbol",evidence,null,null,"DETECTED",null);
    }
    @Test void lazyReconstructionAndNulls() throws Exception {
        try(var db=new JooqMockDatabase()) {
            db.enqueueResult(db.result(names("seq","section","field_name"),
                    new Object[]{1L,"FACT","fact"},new Object[]{2L,"ROOT",null}));
            db.enqueueResult(db.result(properties,
                    new Object[]{1L,"FACT",null,null,null,null,"OBJECT",null},
                    new Object[]{1L,"FACT",null,null,0,"kind","STRING","api"},
                    new Object[]{2L,"ROOT",null,null,null,null,"OBJECT",null},
                    new Object[]{2L,"ROOT",null,null,0,"symbols","ARRAY",null},
                    new Object[]{2L,"ROOT",null,null,1,null,"NULL",null},
                    new Object[]{2L,"ROOT",null,null,1,null,"NUMBER","3"},
                    new Object[]{2L,"ROOT",null,null,1,null,"BOOLEAN","true"}));
            db.enqueueResult(db.result(names("owner_type","field_name","n"),new Object[]{"FINDING","occurrences",1}));
            var result=new KbEvidenceReader(db.dsl(),mapper).full(version,id);
            assertThat(result.get("fact")).isEqualTo(Map.of("kind","api"));
            assertThat(result.get("symbols")).isEqualTo(Arrays.asList(null,3,true));
            var occurrences=(List<?>)result.get("occurrences");
            assertThat(occurrences).hasSize(1);
            db.enqueueResult(db.result(names("seq"),new Object[]{0L}));
            db.enqueueResult(db.result(properties,new Object[]{0L,"OCCURRENCES","o1","debug",null,null,"OBJECT",null}));
            assertThat(occurrences.get(0)).isEqualTo(Map.of("id","o1","configuration","debug"));
            assertThat(occurrences.get(0)).isSameAs(occurrences.get(0));
            assertThatThrownBy(()->occurrences.get(1)).isInstanceOf(IndexOutOfBoundsException.class);
            db.verifyComplete();
        }
    }

    @Test void sectionQueriesAreIndependentAndBounded() throws Exception {
        var finding=finding(Map.of("storageVersion",version.toString()));
        for (String section:KbEvidenceReader.PARTS) try(var db=new JooqMockDatabase()) {
            var reader=new KbEvidenceReader(db.dsl(),mapper);
            db.enqueueResult(db.result(names("count"),new Object[]{1L}));
            db.enqueueResult(db.result(names("seq","id"),new Object[]{0L,"foo"}));
            if(Set.of("STEPS","EDGES","PATHS","BREAKS").contains(section))
                db.enqueueResult(db.result(properties,new Object[]{0L,section,null,null,null,null,"STRING","x"}));
            var page=reader.page(finding,section,"STEP","foo",1,20);
            assertThat(page.items()).hasSize(1);
            assertThat(db.executions().get(1).sql()).contains("version_id","PUBLISHED","owner_type","limit","offset");
            db.enqueueResult(db.result(names("count"),new Object[]{1L}));
            assertThat(reader.page(finding,section,null,null,Integer.MAX_VALUE,200).items()).isEmpty();
            db.verifyComplete();
        }
    }

    @Test void oldRowsKeepOnlyPreviewAndPageRequestedScope() {
        var v=finding(Map.of("finding",Map.of("occurrences",List.of(Map.of("id","one"),Map.of("id","two")),
                "evidenceChain",Map.of("primaryPath",List.of("x"))),"primaryOccurrenceId","two",
                "factKind","api","matchedText","x".repeat(400),"actionable",false,"confidence",0.9,"conclusionStatus","inactive"));
        var reader=new KbEvidenceReader(null,mapper);
        assertThat(reader.page(v,"OCCURRENCES","FINDING","two",1,1).items()).containsExactly(Map.of("id","two"));
        assertThat(reader.page(v,"PATHS",null,null,1,1).items()).containsExactly(Map.of("detail","x"));
        var summary=FindingResponse.summary(v,null);
        assertThat(summary.primaryOccurrenceId()).isEqualTo("two");
        assertThat(summary.occurrenceCount()).isEqualTo(2);
        assertThat(summary.truncatedFields()).isEqualTo(List.of("matchedText"));
        assertThat(summary.conclusion()).containsEntry("status","inactive");
        assertThat(summary.evidence()).doesNotContainKey("finding");
        assertThat(reader.page(finding(Map.of()),"STEPS",null,null,1,1).items()).isEmpty();
    }

    @Test void detailHeaderRetainsLocationAndChainScalarsOnly() {
        var summary=FindingResponse.detailSummary(finding(Map.of("finding",Map.of(
                "fact",Map.of("primaryLocation",Map.of("file","a.c")),
                "evidenceChain",Map.of("status","ok","count",3,"verified",true,"steps",List.of("a"))))),null);
        assertThat(summary.fact()).containsEntry("primaryLocation",Map.of("file","a.c"));
        assertThat(summary.evidenceChain()).containsOnlyKeys("status","count","verified");
    }

    @Test void staleAttemptAndInvalidRelationshipsCannotPublish() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new KbScanRepository(db.dsl(),mapper);
            db.enqueueRows(0).enqueueRows(0).enqueueRows(1).enqueueRows(1);
            assertThatThrownBy(()->repo.append(version,id,Map.of())).isInstanceOf(cn.rvport.backend.worker.TaskAttemptLostException.class);
            assertThatThrownBy(()->repo.publishStorage(version,id,2,0,"hash"))
                    .isInstanceOf(cn.rvport.backend.worker.TaskAttemptLostException.class);
            assertThatThrownBy(()->repo.publishStorage(version,id,2,0,"hash")).hasMessage("KB_FINDING_COUNT_MISMATCH");
            db.enqueueResult(db.result(names("invalid"),new Object[]{1}));
            assertThatIllegalArgumentException().isThrownBy(()->repo.validateStorage(version));
            db.verifyComplete();
        }
    }
}
