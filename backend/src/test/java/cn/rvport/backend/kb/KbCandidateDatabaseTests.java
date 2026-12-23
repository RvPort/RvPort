package cn.rvport.backend.kb;

import static org.assertj.core.api.Assertions.*;
import static cn.rvport.backend.jooq.tables.Findings.FINDINGS;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.DriverManager;
import java.util.*;
import org.jooq.JSONB;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 显式隔离数据库中的临时表；不能把集成测试替代默认单元覆盖率。 */
@EnabledIfEnvironmentVariable(named="RVPORT_KB_CANDIDATE_DB_TEST", matches="true")
class KbCandidateDatabaseTests {
    @Test void typedSqlMatchesJavaAndPaginatesEightHundredFactsBesideLargeSnapshot() throws Exception {
        try (var connection=DriverManager.getConnection(System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL"),
                System.getenv("RVPORT_MIGRATION_TEST_USERNAME"),System.getenv("RVPORT_MIGRATION_TEST_PASSWORD"))) {
            var dsl=DSL.using(connection,SQLDialect.POSTGRES,new org.jooq.conf.Settings().withRenderSchema(false));
            dsl.execute("""
                    create temporary table findings(id uuid primary key, project_id uuid,scan_run_id uuid,source_revision_id uuid,
                    rule_id text,category text,severity text,title text,description text,file_path text,line_start integer,line_end integer,
                    symbol text,evidence jsonb,suggestion text,fingerprint text,status text,created_at timestamptz)
                    """);
            dsl.execute("create index on findings(scan_run_id)");
            dsl.execute("create temporary view kb_finding_summaries as select *,null::text as disposition,null::boolean as uncertain,null::boolean as blocking from findings");
            dsl.execute("create temporary table kb_large_snapshot(payload jsonb)");
            dsl.execute("insert into kb_large_snapshot select jsonb_build_object('evidence',string_agg(md5(i::text),'')) from generate_series(1,1638400) i");
            assertThat(dsl.fetchOne("select octet_length(payload::text) from kb_large_snapshot").get(0,Integer.class)).isGreaterThanOrEqualTo(50*1024*1024);
            String evidencePool=dsl.fetchOne("select payload->>'evidence' from kb_large_snapshot").get(0,String.class);
            var mapper=new ObjectMapper(); var repository=new KbScanRepository(dsl,mapper); UUID run=UUID.randomUUID();
            var expected=new EnumMap<KbCandidatePolicy.View,List<UUID>>(KbCandidatePolicy.View.class);
            for(var view:KbCandidatePolicy.View.values()) expected.put(view,new ArrayList<>());
            int uncertain=0,blocking=0;
            for(int index=0;index<832;index++) {
                int slot=index%26;
                var proof=new LinkedHashMap<String,Object>();
                proof.put("conclusionStatus",slot<4?"inactive":slot<21?"partial":slot<25?"unknown":"complete");
                proof.put("actionable",slot>=4&&slot<21);proof.put("blocking",false);
                String severity=slot==25?"info":"high";
                // 后一半加入非法 JSON 类型、缺失和矛盾，验证 SQL 三值不会漏项。
                if(index>=416) switch(slot%7) {
                    case 0 -> proof.put("actionable","false");
                    case 1 -> proof.remove("blocking");
                    case 2 -> proof.put("blocking",true);
                    case 3 -> proof.put("conclusionStatus",null);
                    case 4 -> proof.put("archReachability","selected");
                    case 5 -> severity="unexpected";
                    default -> { }
                }
                int offset=(index%800)*65536;
                proof.put("rawEvidence",evidencePool.substring(offset,offset+65536));
                UUID id=UUID.randomUUID();
                dsl.execute("insert into findings(id,scan_run_id,rule_id,category,severity,title,file_path,line_start,status,evidence) values (?,?,'avx','porting',?,'AVX','src/vector.cpp',?,'DETECTED',?::jsonb)",
                        id,run,severity,index,mapper.writeValueAsString(proof));
                expected.get(KbCandidatePolicy.View.ALL).add(id);
                var view=KbCandidatePolicy.classify(severity,proof);expected.get(view).add(id);
                if(KbCandidatePolicy.uncertain(severity,proof)) uncertain++;
                if(view==KbCandidatePolicy.View.CANDIDATES&&Boolean.TRUE.equals(proof.get("blocking"))) blocking++;
            }
            dsl.execute("analyze findings");
            for(var view:KbCandidatePolicy.View.values()) {
                var actual=new ArrayList<UUID>();
                for(int page=1;page<=18;page++) actual.addAll(repository.listFindingViews(run,query(page,view)).stream().map(FindingView::id).toList());
                assertThat(actual).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(expected.get(view));
                assertThat(repository.countFindings(run,query(1,view))).isEqualTo(actual.size());
            }
            var counts=repository.findingCounts(run);
            assertThat(counts).isEqualTo(new KbFindingCounts("kb-candidate-v1",832,expected.get(KbCandidatePolicy.View.CANDIDATES).size(),
                    expected.get(KbCandidatePolicy.View.EXCLUDED).size(),expected.get(KbCandidatePolicy.View.HINTS).size(),uncertain,blocking));
            assertThat(repository.countFindings(run,new FindingListRequest(1,50,null,null,null,null,"missing",null,null,null,null,"ALL"))).isZero();
            assertThat(repository.findingCounts(UUID.randomUUID()).raw()).isZero();
            List<Long> timings=new ArrayList<>();
            for(int i=0;i<11;i++) {
                long start=System.nanoTime();
                repository.countFindings(run,query(1,KbCandidatePolicy.View.CANDIDATES));
                repository.listFindingViews(run,query(1,KbCandidatePolicy.View.CANDIDATES));repository.findingCounts(run);
                if(i>0) timings.add((System.nanoTime()-start)/1_000_000);
            }
            Collections.sort(timings);
            System.out.println("KB_CANDIDATE_PERFORMANCE rows=832 snapshotMiB=50 rowEvidenceMiB=52 queryCountPerRequest=3 timingsMs="+timings+" p95Ms="+timings.getLast());
            assertThat(timings.getLast()).isLessThan(2000);
            var sql=dsl.selectCount().from(FINDINGS).where(FINDINGS.SCAN_RUN_ID.eq(run).and(
                    KbCandidatePolicy.category(FINDINGS.EVIDENCE,FINDINGS.SEVERITY).eq("CANDIDATES"))).getSQL(org.jooq.conf.ParamType.INLINED);
            System.out.println("KB_CANDIDATE_SQL "+sql);
            System.out.println("KB_CANDIDATE_EXPLAIN "+dsl.fetch("explain (analyze,buffers) "+sql));
        }
    }
    private FindingListRequest query(int page,KbCandidatePolicy.View view) {
        return new FindingListRequest(page,50,null,null,null,null,null,null,null,"lineStart","asc",view.name());
    }
}
