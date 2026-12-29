package cn.rvport.backend.report.review;

import cn.rvport.backend.ai.enhancement.EnhancementStream;
import com.fasterxml.jackson.databind.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class ReportEvidenceCheckTests {
    final ObjectMapper mapper=new ObjectMapper();
    final ReviewItemSnapshot item=new ReviewItemSnapshot(UUID.randomUUID(),"SCANNER","KB_FINDING",
            UUID.randomUUID(),UUID.randomUUID(),"id","hash",Map.of("evidence",Map.of("finding",Map.of("id","one"))),
            "标题","title","k","a.c",2,1,2,10,null,null,null,null,null,Map.of(),null);
    @TempDir Path tmp;
    Path source;
    @BeforeEach void setup() throws Exception {
        source=Files.createDirectory(tmp.resolve("source"));
        Files.writeString(Files.createDirectory(tmp.resolve("input")).resolve("scan-result.json"),"""
                {"scan":{},"findings":[{"id":"one","fact":{"lines":[{"text":"#if defined(__x86_64__)"}]}}]}
                """);
    }

    ReportAiReviewRuntime.Reviewed review(String id,String verdict,String quote,boolean raw,boolean skip) throws Exception {
        var file=tmp.resolve("out");
        var result=Map.of("verdict",verdict,"note","model note","evidence",
                List.of(Map.of("source","fact.primaryLocation","lines","2","quote",quote,"other",List.of(1))));
        var row=Map.of("id",id,"extensions",Map.of("org.rvport.kb-scanner.enhance-review",result));
        var rows=switch(id) {
            case "duplicate" -> List.of(row,row);
            case "missing" -> List.of(Map.of("id","one"));
            default -> List.of(row);
        };
        mapper.writeValue(file.toFile(),Map.of("schemaVersion","2.0","findings",rows));
        return ExecutorEnhancementTranslator.reviewed(List.of(item),EnhancementStream.read(file,mapper,true).projection(),
                mapper,new ReportSourcePreparation.Prepared(Map.of(),skip?Set.of("a.c"):Set.of("b.c"),
                raw?Set.of("a.c"):Set.of(),source,false));
    }

    @Test void gapsRequireIndependentCitations() throws Exception {
        for(String quote:List.of("missing","x","bad\ufffdtext")) {
            var judged=review("one","not_needed",quote,false,true);
            assertThat(judged.results().getFirst().verdict()).isEqualTo(AiReviewValidator.Verdict.INSUFFICIENT_EVIDENCE);
            assertThat(judged.results().getFirst().reasonEn()).contains("insufficient");
            assertThat(judged.enhancements().getFirst().verdict()).isEqualTo(EnhancementVerdict.KEEP);
        }
        assertThat(review("one","not_needed","__x86_64__",false,true).enhancements().getFirst().verdict())
                .isEqualTo(EnhancementVerdict.REMOVE);
        assertThat(review("one","needs_migration","",false,false).results().getFirst().verdict())
                .isEqualTo(AiReviewValidator.Verdict.CONFIRMED_ISSUE);
    }

    @Test void rawCitationMustBeAtTheActualAnchor() throws Exception {
        for (String charset:List.of("GB18030","windows-1252","UTF-16BE","UTF-16LE")) {
            Files.write(source.resolve("a.c"),"// café\n_mm_add_ps();".getBytes(charset));
            assertThat(review("one","needs_migration","_mm_add_ps",true,false).results().getFirst().verdict())
                    .isEqualTo(AiReviewValidator.Verdict.CONFIRMED_ISSUE);
            assertThat(review("one","not_needed","// café",true,false).enhancements().getFirst().verdict())
                    .isEqualTo(EnhancementVerdict.KEEP);
        }
    }

    @Test void incompleteOrInvalidNeverPublishes() {
        for(String id:List.of("extra","duplicate","missing","","one"))
            assertThatThrownBy(()->review(id,"bogus","text",false,true)).hasMessage("REPORT_AI_OUTPUT_INVALID");
    }

    @Test void v3DoesNotAttemptUtf8WindowForUnavailableSource() throws Exception {
        var buffer=new java.io.ByteArrayOutputStream();
        try(var out=mapper.getFactory().createGenerator(buffer)) {
            new cn.rvport.backend.kb.KbSkillWriter(out,source,null,UUID.randomUUID(),s->true)
                    .write(Map.of("file","a.c","span",Map.of(),"context",Map.of("status","complete")));
        }
        JsonNode view=mapper.readTree(buffer.toByteArray());
        assertThat(view.at("/context/status").asText()).isEqualTo("unavailable");
        assertThat(view.at("/context/lines").size()).isZero();
    }
}
