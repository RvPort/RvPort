package cn.rvport.backend.report.review;

import static org.assertj.core.api.Assertions.*;
import cn.rvport.backend.report.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 额外真实 PostgreSQL 证据；不参与默认独立单测覆盖率。所有业务夹具事务回滚。 */
@EnabledIfEnvironmentVariable(named="RVPORT_REPORT_REVIEW_DB_TEST",matches="true")
class ReportQueryDatabaseTests {
    Connection connection() throws Exception {
        return DriverManager.getConnection(System.getenv("RVPORT_MIGRATION_TEST_JDBC_URL"),
            System.getenv("RVPORT_MIGRATION_TEST_USERNAME"),System.getenv("RVPORT_MIGRATION_TEST_PASSWORD"));
    }
    @Test void repeatableReadKeepsVersionPageAndCountsOnOneSnapshot() throws Exception {
        UUID report=null,project=null,source=null,task=null;
        try(var reader=connection();var writer=connection()) {
            var mapper=new ObjectMapper().findAndRegisterModules();
            reader.setAutoCommit(false);var read=DSL.using(reader,SQLDialect.POSTGRES);var repo=new ReviewWorkspaceRepository(read,mapper);
            var fixture=seed(read,repo,mapper);report=fixture.reportId();project=fixture.manifest().projectId();source=fixture.manifest().sourceRevisionId();
            task=read.fetchOne("select task_id from reports where id=?",report).get(0,UUID.class);
            repo.rebuildProjection(report,fixture.manifest());reader.commit();reader.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            var query=new ReviewItemQuery(1,10,null,"PENDING_REVIEW",null,null,null,null,null,null,null,null);
            var before=repo.page(report,query);var version=repo.draft(report).orElseThrow().version();
            UUID item=UUID.fromString(before.page().items().getFirst().get("id").toString());
            writer.setAutoCommit(false);var write=DSL.using(writer,SQLDialect.POSTGRES);var mutations=new ReviewWorkspaceRepository(write,mapper);
            mutations.lockProject(project);mutations.updateDecision(report,item,new ReviewDecision(ReviewState.TO_FIX,null,null),null);
            assertThat(mutations.advanceDraft(report,version)).isTrue();writer.commit();
            assertThat(repo.page(report,query)).isEqualTo(before);assertThat(repo.draft(report).orElseThrow().version()).isEqualTo(version);
            reader.commit();assertThat(repo.page(report,query).page().total()).isEqualTo(before.page().total()-1);
            assertThat(repo.draft(report).orElseThrow().version()).isEqualTo(version+1);reader.rollback();
        } finally {
            if(report!=null) try(var cleanup=connection()) {
                var db=DSL.using(cleanup,SQLDialect.POSTGRES);
                db.execute("delete from report_review_items where report_id=?",report);
                db.execute("delete from report_review_drafts where report_id=?",report);
                db.execute("delete from report_review_runs where report_id=?",report);
                db.execute("delete from reports where id=?",report);db.execute("delete from tasks where id=?",task);
                db.execute("delete from source_revisions where id=?",source);db.execute("delete from projects where id=?",project);
            }
        }
    }
    @Test void sqlMatchesMemoryOracleForEverySortAndFilterAndAtomicProjectionWrites() throws Exception {
        try(var conn=connection()) {
            conn.setAutoCommit(false);
            try {
                var db=DSL.using(conn,SQLDialect.POSTGRES);var mapper=new ObjectMapper().findAndRegisterModules();
                var repo=new ReviewWorkspaceRepository(db,mapper);var fixture=seed(db,repo,mapper);
                UUID report=fixture.reportId();
                repo.rebuildProjection(report,fixture.manifest());assertThat(repo.projectionReady(report)).isTrue();
                var all=repo.items(report);
                List<String> keywords=Arrays.asList(null,"","%_\\","source-body","AI-BODY","manual-body","固定","exclude-body","hidden-token","firstsecond","İ");
                for(String field:List.of("createdAt","path","line","riskLevel","reviewState","title")) {
                    for(String order:List.of("asc","desc")) for(String keyword:keywords) {
                        var query=new ReviewItemQuery(2,3,null,null,null,null,null,null,null,keyword,field,order);
                        var expected=query.filteredPage(all);var actual=repo.page(report,query);
                        assertThat(actual).as("%s %s %s",field,order,keyword).isEqualTo(expected);
                    }
                    var paged=new ArrayList<Map<String,Object>>();
                    for(int number=1;number<=12;number++) paged.addAll(repo.page(report,
                        new ReviewItemQuery(number,3,null,null,null,null,null,null,null,null,field,"desc")).page().items());
                    assertThat(paged).isEqualTo(new ReviewItemQuery(1,200,null,null,null,null,null,null,null,null,field,"desc").apply(all).items());
                }
                for(String[] filters:List.of(new String[]{"TO_FIX","MANUAL",null,null,null,"f"},
                        new String[]{null,"SCANNER","KB_FINDING","API","HIGH",null},new String[]{"wrong",null,null,null,null,null})) {
                    var query=new ReviewItemQuery(1,200,null,filters[0],filters[1],filters[2],filters[3],filters[4],filters[5],null,null,null);
                    assertThat(repo.page(report,query)).isEqualTo(query.filteredPage(all));
                }
                var id=UUID.fromString(all.getFirst().get("id").toString());
                var savepoint=conn.setSavepoint();
                repo.updateDecision(report,id,new ReviewDecision(ReviewState.EXCLUDED,ReviewState.TO_FIX,"new-only"),"New-only");
                assertThat(repo.projectionReady(report)).isTrue();
                var query=new ReviewItemQuery(1,10,null,null,null,null,null,null,null,"new-only",null,null);
                assertThat(repo.page(report,query).page().total()).isEqualTo(1);
                conn.rollback(savepoint);assertThat(repo.page(report,query).page().total()).isZero();
                db.execute("update report_review_items set original_snapshot=original_snapshot || '{\"migrationState\":\"MIGRATED\",\"migrationRunId\":\"trace\"}' where report_id=?",report);
                assertThat(repo.projectionReady(report)).isTrue();
                assertThat(repo.items(report).getFirst().get("originalSnapshot").toString()).contains("MIGRATED");
                db.execute("update report_review_items set original_snapshot=original_snapshot - 'migrationState' - 'migrationRunId' where report_id=?",report);
                assertThat(repo.projectionReady(report)).isTrue();
                db.execute("update report_review_items set title='old-app-update' where id=?",id);
                assertThat(repo.projectionReady(report)).isFalse();
                assertThatThrownBy(()->repo.page(report,query)).hasMessageContaining("索引");
                repo.rebuildProjection(report,fixture.manifest());assertThat(repo.projectionReady(report)).isTrue();
                assertThat(repo.items(report)).hasSize(all.size());
                db.execute("delete from report_item_query_projections where item_id=?",id);
                assertThat(repo.projectionReady(report)).isFalse();
                repo.rebuildProjection(report,fixture.manifest());assertThat(repo.projectionReady(report)).isTrue();
                var pointer=mapper.readTree(db.fetchSingle("select manifest::text from report_review_runs where report_id=?",report)
                        .get(0,String.class));
                assertThat(pointer.path("format").asInt()).isEqualTo(2);
                assertThat(pointer.has("items")).isFalse();
                assertThat(repo.json(repo.manifest(report))).isEqualTo(repo.json(fixture.manifest()));
                assertThat(repo.draft(report).orElseThrow().version()).isZero();
                assertThat(db.fetchOne("select count(*) from report_review_events where report_id=?",report).get(0,Long.class)).isZero();
            } finally {conn.rollback();}
        }
    }
    record Fixture(UUID reportId,ReportReviewManifest manifest) { }
    Fixture seed(DSLContext db,ReviewWorkspaceRepository repo,ObjectMapper mapper) {
        UUID actor=db.fetchOne("select id from users where username='admin'").get(0,UUID.class),project=UUID.randomUUID(),source=UUID.randomUUID(),task=UUID.randomUUID(),report=UUID.randomUUID();
        db.execute("insert into projects(id,name,stage,status,created_by) values(?,'query-sql','PROJECT_CREATED','ACTIVE',?)",project,actor);
        db.execute("insert into source_revisions(id,project_id,revision_type,is_active,created_by) values(?,?,'ARCHIVE',true,?)",source,project,actor);
        db.execute("insert into tasks(id,project_id,type,status,input_snapshot,created_by) values(?,?,'REPORT_GENERATE','SUCCEEDED','{}',?)",task,project,actor);
        new ReportRepository(db,mapper).createEvaluation(report,project,source,task,"query SQL",actor);
        var items=new ArrayList<ReviewItemSnapshot>();var ai=new ArrayList<AiReviewValidator.Result>();
        var names=List.of("first","中文","😀","\uE000","İ","Z");var risks=Arrays.asList("CRITICAL","HIGH","MEDIUM","LOW","INFO","COMMENT","unknown",null);
        for(int i=0;i<32;i++) {
            UUID id=i==0?new UUID(0,0):UUID.randomUUID();boolean manual=i%2==0;String risk=risks.get(i%risks.size());
            var original=new HashMap<String,Object>();original.put("riskLevel",risk);original.put("findingKind","API");original.put("description","source-body %_\\");original.put("hiddenId","hidden-token");
            var state=ReviewState.values()[i%3];var decision=new ReviewDecision(state,state==ReviewState.EXCLUDED?ReviewState.TO_FIX:null,state==ReviewState.EXCLUDED?"exclude-body":null);
            items.add(new ReviewItemSnapshot(id,manual?"MANUAL":"SCANNER",manual?null:"KB_FINDING",UUID.randomUUID(),manual?null:UUID.randomUUID(),
                id.toString(),"hash",original,names.get(i%names.size()),"second","f",i%4==0?null:"src/"+names.get(i%names.size()),i%3==0?null:i,1,i,2,"hash",null,
                manual?Map.of("description","manual-body"):null,decision,null,Map.of(),actor));
            ai.add(new AiReviewValidator.Result(id,AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE,"AI-body","AI-body",null,null,List.of()));
        }
        var manifest=new ReportReviewManifest(project,source,"ctx",ReportMode.STANDARD,new ReportInputSelectionPolicy.Selection(project,source,"ctx",List.of()),
            new ReportSourceSnapshotService.Manifest(source,"hash",List.of(),null),items,null,null,null,
            Map.of("items",Map.of(items.getFirst().id().toString(),List.of(Map.of("message","固定")))));
        repo.createRun(report,manifest,actor,null);repo.initializeDraft(report,true,items,ai);
        var times=List.of("2026-11-01T00:00:00Z","2026-11-01T00:00:01.2Z","2026-11-01T09:00:00+09:00","2026-11-01T00:00:00.001Z");
        for(int i=0;i<items.size();i++) db.execute("update report_review_items set created_at=?::timestamptz where id=?",times.get(i%times.size()),items.get(i).id());
        return new Fixture(report,manifest);
    }
}
