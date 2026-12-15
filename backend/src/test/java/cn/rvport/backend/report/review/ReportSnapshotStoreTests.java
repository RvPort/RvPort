package cn.rvport.backend.report.review;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.testfixture.JooqMockDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.jooq.*;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

class ReportSnapshotStoreTests {
    final ObjectMapper mapper=new ObjectMapper();
    final UUID project=UUID.randomUUID(),source=UUID.randomUUID(),run=UUID.randomUUID(),item=UUID.randomUUID(),
            report=UUID.randomUUID(),version=UUID.randomUUID(),ref=UUID.randomUUID();
    final Map<String,Object> raw=Map.of("id",ref.toString(),"evidence",Map.of("storageVersion",version.toString()));
    final Map<String,Object> delta=Map.of("sourceRefId",ref.toString(),"sourceType","KB_FINDING");
    final ReportSourceSnapshotService.File file=new ReportSourceSnapshotService.File("k","foo.c","digest",99,null,false,null);
    final ReviewItemSnapshot snapshot=new ReviewItemSnapshot(item,"SCANNER","KB_FINDING",run,ref,"stable","hash",
        raw,"待处理","Action","k","foo.c",1,2,3,4,"digest",null,null,
        new ReviewDecision(ReviewState.TO_FIX,null,null),null,Map.of(),project);

    ReportReviewManifest manifest(boolean content) {
        Map<String,Object> candidate=new LinkedHashMap<>(raw);
        candidate.putAll(delta);
        var selected=new ReportInputSelectionPolicy.Source("KB_FINDING",run,"SUCCEEDED",null,null,Map.of(),
                content?List.of(raw):List.of(),content?List.of(candidate):List.of());
        return new ReportReviewManifest(project,source,"ctx",ReportMode.STANDARD,
                new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of(selected)),
                new ReportSourceSnapshotService.Manifest(source,"s",List.of(file),null),
                List.of(snapshot),null,null,null,content?Map.of("items",Map.of(item.toString(),List.of("frozen"))):null);
    }

    static Field<?>[] fields(String... keys) {return Arrays.stream(keys).map(DSL::field).toArray(Field[]::new);}
    JSONB json(Object obj) throws Exception {return JSONB.valueOf(mapper.writeValueAsString(obj));}

    @Test void freezesAndLoadsUsingOnlyImmutableVersion() throws Exception {
        for(boolean content:List.of(true,false)) try(var db=new JooqMockDatabase()) {
            var repo=new ReviewWorkspaceRepository(db.dsl(),mapper);
            var manifest=manifest(content);
            db.enqueueResult(db.result(fields("incompatible")));
            for(int i=0;i<(content?7:6);i++) db.enqueueRows(1);
            repo.createRun(report,manifest,project,null);
            assertThat(db.executions().getFirst().sql()).contains("resultStorage");
            assertThat(db.executions().get(1).bindings()[5].toString()).contains("itemCount").doesNotContain("originalSnapshot");
            var header=JSONB.valueOf(db.executions().get(2).bindings()[4].toString());
            assertThat(header.data()).doesNotContain("originalSnapshot","sourceRefId");
            if(content) assertThat(db.executions().get(4).bindings()[4].toString()).contains("sourceRefId").doesNotContain("evidence");
            db.enqueueResult(db.result(new Field[]{DSL.field("manifest",JSONB.class),DSL.field("format_version",UUID.class)},
                    new Object[]{header,version}));
            db.enqueueResult(db.result(new Field[]{DSL.field("metadata",JSONB.class),DSL.field("ordinal",Integer.class),
                    DSL.field("raw_count",Long.class),DSL.field("candidate_count",Long.class),DSL.field("source_type",String.class),
                    DSL.field("run_id",UUID.class)},new Object[]{json(Map.of("execution",Map.of(),"status","SUCCEEDED")),
                    0,content?1L:0L,content?1L:0L,"KB_FINDING",run}));
            db.enqueueResult(db.result(new Field[]{DSL.field("metadata",JSONB.class),DSL.field("candidate_delta",JSONB.class)},
                    content?new Object[][]{{json(raw),json(delta)}}:new Object[0][]));
            db.enqueueResult(db.result(new Field[]{DSL.field("metadata",JSONB.class)},new Object[]{json(file)}));
            db.enqueueResult(db.result(new Field[]{DSL.field("metadata",JSONB.class),DSL.field("display_evidence",JSONB.class)},
                    new Object[]{json(snapshot),json(content?List.of("frozen"):null)}));
            assertThat(repo.manifest(report)).isEqualTo(manifest);
            db.verifyComplete();
        }
    }

    @Test void rejectsMissingRowsAndConflictingPublication() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var store=new ReportSnapshotStore(db.dsl(),mapper);
            for(int i=0;i<4;i++) db.enqueueRows(1);
            db.enqueueRows(0);
            assertThatThrownBy(()->store.freeze(report,version,manifest(false))).hasMessage("REPORT_STORAGE_CONFLICT");
            db.enqueueResult(db.result(new Field[]{DSL.field("metadata",JSONB.class),DSL.field("ordinal",Integer.class),
                DSL.field("raw_count",Long.class),DSL.field("candidate_count",Long.class)},
                new Object[]{json(Map.of()),0,1L,1L}));
            db.enqueueResult(db.result(fields("metadata","candidate_delta")));
            assertThatThrownBy(()->store.load(version,json(ReportSnapshotStore.header(manifest(true)))))
                    .hasMessage("REPORT_SOURCE_COUNT_MISMATCH");
            db.verifyComplete();
        }
        assertThat(ReportSnapshotStore.reference(null)).isNull();
        assertThat(ReportSnapshotStore.reference(Map.of("evidence",Map.of()))).isNull();
        assertThat(ReportSnapshotStore.reference(raw)).isEqualTo(version);
        assertThat(ReportSnapshotStore.delta(raw,Map.of("id","changed"))).containsEntry("id","changed");
    }

    @Test void agentResolvesFullFixedEvidenceOnlyAtMaterialization() throws Exception {
        try(var db=new JooqMockDatabase();var workspace=new ReportAiWorkspace(mapper,ReportAiBudget.defaults(),null)) {
            var reader=new cn.rvport.backend.kb.KbEvidenceReader(db.dsl(),mapper);
            db.enqueueResult(db.result(fields("seq","section","field_name"),new Object[]{0L,"ROOT",null}));
            db.enqueueResult(db.result(fields("seq","section","parent","field_name","value_type","val"),
                new Object[]{0L,"ROOT",null,null,"OBJECT",null},new Object[]{0L,"ROOT",0,"id","STRING","first"}));
            db.enqueueResult(db.result(fields("owner_type","field_name","n")));
            var tree=mapper.valueToTree(workspace.materialize(snapshot,reader));
            assertThat(tree.at("/originalSnapshot/evidence/finding/id").asText()).isEqualTo("first");
            assertThat(mapper.valueToTree(snapshot).at("/originalSnapshot/evidence/finding").isMissingNode()).isTrue();
            db.verifyComplete();
        }
    }
}
