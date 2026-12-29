package cn.rvport.backend.report.review;

import cn.rvport.backend.worker.TaskExecutionContext;
import cn.rvport.backend.task.TaskView;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;
import org.jooq.DSLContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReportBatchReviewTests {
    @TempDir Path root;
    final ObjectMapper mapper=new ObjectMapper();
    final TaskExecutionContext context=mock(TaskExecutionContext.class);
    final DSLContext db=mock(DSLContext.class);
    final Map<String,String> stored=new HashMap<>();
    Path input,spool;
    ReportSourcePreparation.Prepared prepared;
    ReviewBatchCheckpoints checkpoints;
    ReportAiBudget budget=ReportAiBudget.defaults();

    @BeforeEach void setup() throws Exception {
        input=Files.createDirectory(root.resolve("input")).resolve("scan-result.json");
        spool=root.resolve("temp.json");
        prepared=new ReportSourcePreparation.Prepared(Map.of(),Set.of(),Set.of(),root.resolve("source"),false);
        when(context.task()).thenReturn(new TaskView(UUID.randomUUID(),UUID.randomUUID(),"REPORT_GENERATE",
                cn.rvport.backend.task.TaskStatus.RUNNING,0,null,UUID.randomUUID(),null,null,null,null,60,null,null,0));
        when(context.publish(any())).thenAnswer(i->i.<Supplier<?>>getArgument(0).get());
        when(db.execute(contains("insert into report_ai_review_checkpoints"),any(UUID.class),anyString(),anyString(),anyInt(),anyString()))
                .thenAnswer(i->{stored.put(Arrays.toString(Arrays.copyOfRange(i.getArguments(),1,5)),i.getArgument(5));return 1;});
        when(db.fetchOne(contains("from report_ai_review_checkpoints"),any(UUID.class),anyString(),anyString(),anyInt())).thenAnswer(i->{
            String saved=stored.get(Arrays.toString(Arrays.copyOfRange(i.getArguments(),1,5)));
            if(saved==null)return null;
            var row=mock(org.jooq.Record.class);
            when(row.get("payload",String.class)).thenReturn(saved);
            return row;
        });
        checkpoints=new ReviewBatchCheckpoints(db,mapper,context,"config","image","src");
    }

    private ReviewItemSnapshot item(String id) {
        Map<String,Object> finding=new LinkedHashMap<>();
        finding.put("id",id);
        finding.put("fact",Map.of("text","示例\n".repeat(15)));
        if(!id.equals("empty")) finding.put("conclusion",Map.of("archReachability","inactive",
                "blocking",true,"findingType","hint"));
        return new ReviewItemSnapshot(UUID.randomUUID(),"SCANNER","KB_FINDING",null,null,"i","e",
                Map.of("evidence", Map.of("finding",finding)), "title","Title","key","src/a.c",1,1,1,2,
                "hash",null,null,new ReviewDecision(ReviewState.PENDING_REVIEW,null,null),null,Map.of(),null);
    }

    private ReviewBatchPlan plan(List<ReviewItemSnapshot> items,long bytes) throws Exception {
        var base=mapper.readTree("{\"schemaVersion\":\"3.0\",\"summary\":{\"files\":67,\"issues\":999}}");
        var limits=new ReportAiBudget(budget.maxBatchItems(),budget.maxIndexPageBytes(),budget.maxReadBytes(),
                budget.maxTotalItems(),budget.maxWorkspaceBytes(),budget.maxBatchOutputBytes(),budget.maxActiveSeconds(),
                budget.batchingEnabled(),bytes);
        var plan=new ReviewBatchPlan(mapper,base,limits,context);
        ExecutorEnhancementProjector.write(items,mapper,base,null,spool,prepared,plan);
        return plan;
    }

    @Test void disabledBatchingRunsAllItemsOnceAndKeepsSafetyLimits() throws Exception {
        var items=java.util.stream.IntStream.range(0,218).mapToObj(i->item("f"+i)).toList();
        budget=new ReportAiBudget(1,4096,4096,218,1L<<30,budget.maxBatchOutputBytes(),7200,false,1);
        var result=runner().run(plan(items,1),spool,items,()->{
            var doc=mapper.readTree(input.toFile());
            assertThat(doc.path("summary").path("findings").asInt()).isEqualTo(218);
            assertThat(doc.path("findings").size()).isEqualTo(218);
            // Simulate the size of a full 218-finding review without buffering the serialized file.
            String evidence="x".repeat(224*1024);
            for (var row:doc.path("findings"))
                ((com.fasterxml.jackson.databind.node.ObjectNode)row).put("evidence",evidence).putObject("extensions")
                        .putObject("org.rvport.kb-scanner.enhance-review").put("verdict","uncertain");
            Path output=root.resolve("all.json");
            mapper.writeValue(output.toFile(),doc);
            assertThat(Files.size(output)).isBetween(47L<<20,49L<<20);
            return output;
        });
        assertThat(result.summary()).containsEntry("batches",1).containsEntry("valid",218);
        assertThat(result.results()).hasSize(218);
        verifyNoInteractions(db);
        budget=new ReportAiBudget(1,4096,4096,217,1L<<30,32L<<20,7200,false,1);
        assertThatThrownBy(()->plan(items,1)).hasMessage("REPORT_AI_REVIEW_INPUT_TOO_LARGE");
        budget=new ReportAiBudget(1,4096,4096,218,8192,1024,7200,false,1);
        assertThatThrownBy(()->plan(items,1)).isInstanceOfSatisfying(ReportAiFailure.class,
                e->assertThat(e.diagnostics()).containsEntry("limitKind","BATCH_INPUT"));
    }

    @Test void configuredOutputLimitIsInclusiveAndAppliesWithoutBatching() throws Exception {
        var items=List.of(item("a"));
        budget=new ReportAiBudget(1,4096,4096,1,8192,4096,7200,false,0);
        ReportBatchReview.Execute execute=()->{
            Path output=reply("a","new");
            return Files.writeString(output," ".repeat(4096-(int)Files.size(output)),StandardOpenOption.APPEND);
        };
        assertThat(runner().run(plan(items,0),spool,items,execute).results()).hasSize(1);
        assertThatThrownBy(()->runner().run(plan(items,0),spool,items,()->
                Files.writeString(execute.run()," ",StandardOpenOption.APPEND)))
                .hasMessage("REPORT_AI_OUTPUT_LIMIT_EXCEEDED")
                .isInstanceOfSatisfying(ReportAiFailure.class,e->assertThat(e.diagnostics())
                        .containsEntry("limitKind","BATCH_OUTPUT").containsEntry("actual",4097L)
                        .containsEntry("limit",4096L).containsEntry("retryable",false));
    }

    @Test void configurableCountOnlyAndByteThreshold() throws Exception {
        var items=java.util.stream.IntStream.range(0,218).mapToObj(i->item("f"+i)).toList();
        budget=new ReportAiBudget(64,4096,4096,10000,1L<<30,32L<<20,7200,true,0);
        assertThat(plan(items,0).finish()).extracting(b->b.items().size()).containsExactly(64,64,64,26);
        assertThat(plan(items,1024).finish()).allSatisfy(b->assertThat(b.bytes()).isLessThanOrEqualTo(1024));
        budget=new ReportAiBudget(64,4096,4096,10000,1L<<30,1024,7200,true,0);
        assertThat(plan(items,0).finish()).allSatisfy(b->assertThat(b.bytes()).isLessThanOrEqualTo(1024));
    }

    @Test void exactBytesCountsSortingAndBoundaries() throws Exception {
        var rows=List.of(item("f2"),item("f1"),item("empty"));
        var all=plan(rows,10000).finish().getFirst();
        assertThat(plan(rows,all.bytes()).finish()).hasSize(1);
        var slices=plan(rows,all.bytes()-1).finish();
        assertThat(slices).hasSize(2);
        List<String> ids=new ArrayList<>();
        for(var batch:slices) {
            assertThat(batch.materialize(spool,input)).isEqualTo(SourceSelection.hash(Files.readAllBytes(input)));
            assertThat(Files.size(input)).isEqualTo(batch.bytes());
            var doc=mapper.readTree(input.toFile());
            assertThat(doc.path("schemaVersion").asText()).isEqualTo("2.0");
            var summary=doc.path("summary");
            assertThat(summary.path("files").asInt()).isEqualTo(67);
            assertThat(summary.path("findings").asInt()).isEqualTo(batch.items().size());
            for(String key:List.of("blocking","inactiveOrGuarded","hints"))
                assertThat(summary.path(key).asInt()).isOne();
            assertThat(summary.path("issues").asInt()).isEqualTo(batch.items().size()-1);
            for(var f:doc.path("findings")) ids.add(f.path("id").asText());
        }
        assertThat(ids).containsExactly("empty","f1","f2");
        assertThat(plan(rows,1).finish()).hasSize(3);
        var many=java.util.stream.IntStream.range(0,218).mapToObj(i->item("f"+i)).toList();
        assertThat(plan(many,1<<20).finish()).extracting(b->b.items().size()).containsExactly(32,32,32,32,32,32,26);
    }

    private ReportBatchReview runner() { return new ReportBatchReview(mapper,budget,context,prepared,checkpoints); }

    private Path reply(String id,String extra) throws IOException {
        assertThat(root.resolve("output")).doesNotExist();
        var dir=Files.createDirectory(root.resolve("output"));
        var doc=mapper.readTree(input.toFile());
        assertThat(doc.path("findings").get(0).path("id").asText()).isEqualTo(id);
        var output=mapper.createObjectNode().put("schemaVersion","2.0");
        var findings=output.putArray("findings");
        findings.addObject().put("id",id).putObject("extensions").putObject("org.rvport.kb-scanner.enhance-review")
                .put("verdict","needs_migration").put("note","核实");
        findings.addObject().put("id",extra);
        return Files.write(dir.resolve("scan-result-enhanced.json"),mapper.writeValueAsBytes(output));
    }

    @Test void resumeAfterMiddleFailureAndDeduplicateNewIds() throws Exception {
        var items=List.of(item("a"),item("b"),item("c"));
        var seen=new ArrayList<String>();
        ReportBatchReview.Execute execute=()->{
            var id=mapper.readTree(input.toFile()).path("findings").get(0).path("id").asText();
            seen.add(id);
            if(seen.size()==2)throw new IOException("AI_ENHANCE_SCAN_OUTPUT_MISSING");
            return reply(id,"new");
        };
        assertThatThrownBy(()->runner().run(plan(items,1),spool,items,execute))
                .isInstanceOf(ReportAiFailure.class).hasMessage("REPORT_AI_OUTPUT_MISSING");
        assertThat(stored).hasSize(1);
        var result=runner().run(plan(items,1),spool,items,execute);
        assertThat(seen).containsExactly("a","b","b","c");
        assertThat(result.summary()).containsEntry("restoredBatches",1).containsEntry("novelFindings",1);
        assertThat(result.results()).hasSize(3).allSatisfy(r->assertThat(r.verdict()).isEqualTo(AiReviewValidator.Verdict.CONFIRMED_ISSUE));
        assertThat(result.enhancements()).hasSize(3);
        verify(context).progress(eq(64),contains("3/3"),contains("3/3"));
        checkpoints=new ReviewBatchCheckpoints(db,mapper,context,"new-config","image","src");
        assertThat(runner().run(plan(items,1),spool,items,execute).summary()).containsEntry("restoredBatches",0);
        assertThat(stored).hasSize(6);
        stored.replaceAll((k,v)->"[]");
        assertThatThrownBy(()->runner().run(plan(items,1),spool,items,execute)).hasMessage("REPORT_AI_OUTPUT_INVALID");
    }

    @Test void rejectCrossBatchAndMalformedOutputAndDoNotRememberFailure() throws Exception {
        var items=List.of(item("a"),item("b"));
        assertThatThrownBy(()->runner().run(plan(items,1),spool,items,()->reply("a","b")))
                .hasMessage("REPORT_AI_OUTPUT_INVALID");
        assertThatThrownBy(()->runner().run(plan(items,1),spool,items,()->input.resolveSibling("missing")))
                .isInstanceOf(NoSuchFileException.class);
        assertThatThrownBy(()->runner().run(plan(items,1),spool,items,()->Files.writeString(root.resolve("invalid"),"{}")))
                .hasMessage("REPORT_AI_OUTPUT_INVALID");
        assertThat(stored).isEmpty();
        assertThatThrownBy(()->plan(List.of(item("a"),item("a")),1)).hasMessage("REPORT_AI_REVIEW_INPUT_INVALID");
        var b=plan(items,1).finish().getFirst();
        var bad=new ReviewBatchCheckpoints.Verified(List.of(),List.of(),Set.of(),0);
        assertThatThrownBy(()->bad.validate(b)).hasMessage("REPORT_AI_REVIEW_INCOMPLETE");
        Files.writeString(spool,"");
        assertThatThrownBy(()->b.materialize(spool,input)).hasMessage("REPORT_AI_INDEX_INVALID");
    }

    @Test void limitsAreNotSilentlyTruncated() throws Exception {
        var items=List.of(item("a"),item("b"));
        budget=new ReportAiBudget(2,4096,4096,1,8192,4096,1,true,1000);
        assertThatThrownBy(()->plan(items,1000)).hasMessage("REPORT_AI_REVIEW_INPUT_TOO_LARGE");
        budget=new ReportAiBudget(2,4096,4096,5,8192,8,1,true,1000);
        assertThatThrownBy(()->plan(items,1000)).hasMessage("REPORT_AI_REVIEW_INPUT_TOO_LARGE");
        budget=new ReportAiBudget(2,4096,4096,5,16,8,1,true,1000);
        assertThatThrownBy(()->plan(items,1000)).hasMessage("REPORT_AI_REVIEW_INPUT_TOO_LARGE");
        budget=ReportAiBudget.defaults();
        var plan=plan(items,1);
        budget=new ReportAiBudget(2,4096,4096,5,16,8,1,true,1000);
        assertThatThrownBy(()->runner().run(plan,spool,items,()->input)).hasMessage("REPORT_AI_OUTPUT_LIMIT_EXCEEDED");
    }
}
