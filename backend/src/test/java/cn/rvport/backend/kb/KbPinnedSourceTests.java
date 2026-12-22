package cn.rvport.backend.kb;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.testfixture.JooqMockDatabase;
import cn.rvport.backend.worker.TaskAttemptLostException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class KbPinnedSourceTests {
    @TempDir Path root;
    final UUID id=UUID.randomUUID();
    final ObjectMapper mapper=new ObjectMapper();
    final FindingView finding=new KbStorageTests().finding(Map.of("storageVersion",id.toString(),"schemaVersion","3.0"));

    private KbPinnedSource source(String text,int line,int left,int end,int right) throws IOException {
        Files.writeString(root.resolve("a.c"),text);
        return new KbPinnedSource("a.c",line,left,end,right,KbEvidenceRows.hash(text));
    }

    @Test void bytesToUtf16AndIntegrity() throws Exception {
        var key=source("前\r\n中😀z\r\nnext",2,4,3,1);
        var result=key.read(root,finding);
        assertThat(result.lines()).extracting("text").containsExactly("前","中😀z","next");
        assertThat(result.lines()).extracting("highlighted").containsExactly(false,true,false);
        assertThat(result.sourceRevisionId()).isEqualTo(finding.sourceRevisionId());
        assertThat(result.columnUnit()).isEqualTo("utf8-byte");
        assertThat(KbPinnedSource.editorColumn("中😀z",8)).isEqualTo(4);
        assertThat(KbPinnedSource.editorColumn("é",3)).isEqualTo(2);
        assertThatThrownBy(()->KbPinnedSource.editorColumn("中😀",5)).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("FINDING_SOURCE_RANGE_UNREADABLE");
        Files.writeString(root.resolve("a.c"),"changed");
        assertThatThrownBy(()->key.read(root,finding)).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("FINDING_SOURCE_DIGEST_MISMATCH");
        Files.delete(root.resolve("a.c"));
        assertThatThrownBy(()->key.read(root,finding)).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("FINDING_SOURCE_FILE_NOT_FOUND");
    }

    @Test void boundedWindowsAndInvalidSpans() throws Exception {
        var key=source("x\n".repeat(500),35,1,35,2);
        var window=key.read(root,finding);
        assertThat(window.startLine()).isEqualTo(15);
        assertThat(window.endLine()).isEqualTo(55);
        assertThat(window.truncated()).isFalse();
        assertThat(source("x\n".repeat(600),35,1,460,2).read(root,finding).lines()).hasSize(256);
        assertThat(source("x".repeat(40000)+"\n"+"z".repeat(40000),1,1,2,2).read(root,finding).truncated()).isTrue();
        assertThat(source("x".repeat(40000)+"\n"+"z".repeat(40000),1,1,1,2).read(root,finding).truncated()).isTrue();
        for(int[] span:List.of(new int[]{0,1,1,1},new int[]{2,1,1,1},new int[]{1,0,1,1},
                new int[]{1,1,1,0},new int[]{1,2,1,1},new int[]{3,1,3,2},new int[]{1,1,2,2},new int[]{1,1,1,6})) {
            assertThatThrownBy(()->source("ab",span[0],span[1],span[2],span[3]).read(root,finding))
                    .isInstanceOf(ApiException.class);
        }
        for(int n:List.of(65537,262145))
            assertThatThrownBy(()->source("x".repeat(n),1,1,1,2).read(root,finding)).isInstanceOf(ApiException.class);
    }

    @Test void memberIdentityAndLookup() throws Exception {
        assertThat(KbPinnedSource.section(null,null)).isEqualTo("FACT");
        assertThat(KbPinnedSource.section("stepId","a")).isEqualTo("STEPS");
        assertThat(KbPinnedSource.section("occurrenceId","x")).isEqualTo("OCCURRENCES");
        for (var val:List.of("","bad","x".repeat(513)))
            assertThatThrownBy(()->KbPinnedSource.section("file",val)).isInstanceOf(ApiException.class);
        assertThatThrownBy(()->KbPinnedSource.section("stepId",null)).isInstanceOf(ApiException.class);
        try(var db=new JooqMockDatabase()) {
            var reader=new KbEvidenceReader(db.dsl(),mapper);
            var names=KbStorageTests.names("file_path","line_start","column_start","line_end","column_end","sha256");
            db.enqueueResult(db.result(names,new Object[]{"a.c",1,1,1,2,"abc"}));
            assertThat(reader.location(finding,"stepId","first").file()).isEqualTo("a.c");
            db.enqueueResult(db.result(names));
            assertThatThrownBy(()->reader.location(finding,"occurrenceId","other")).isInstanceOf(ApiException.class);
            db.enqueueResult(db.result(KbStorageTests.names("sha256"),new Object[]{"hash"}));
            assertThat(reader.fileDigest(id,"a.c")).isEqualTo("hash");
            assertThat(FindingResponse.summary(finding,null).contextMode()).isEqualTo("onDemand");
        }
    }

    @Test void dictionaryValidation() throws Exception {
        try(var db=new JooqMockDatabase()) {
            var repo=new KbScanRepository(db.dsl(),mapper);
            db.enqueueRows(0);
            assertThatThrownBy(()->repo.resolveV3(id,id,"manifest","input")).isInstanceOf(TaskAttemptLostException.class);
            db.enqueueRows(1).enqueueRows(2).enqueueResult(db.result(KbStorageTests.names("id"),new Object[]{1}));
            assertThatThrownBy(()->repo.resolveV3(id,id,"manifest","input")).isInstanceOf(IllegalArgumentException.class);
            db.enqueueRows(1).enqueueRows(2);
            for(int i=0;i<5;i++) db.enqueueResult(db.result(KbStorageTests.names("id")));
            db.enqueueRows(2);
            repo.resolveV3(id,id,"manifest","input");
            db.verifyComplete();
        }
    }

    @Test void materializesOnlySelectedContexts() throws Exception {
        var file=source("中😀z\nnext",1,4,1,8);
        try(var db=new JooqMockDatabase()) {
        var reader=new KbEvidenceReader(db.dsl(),mapper);
        db.enqueueResult(db.result(KbStorageTests.names("sha256"),new Object[]{file.sha()}));
        var out=new ByteArrayOutputStream();
        try(var writer=mapper.getFactory().createGenerator(out)) {
            var adapter=new KbSkillWriter(writer,root,reader,id);
            Map<?,?> location=mapper.readValue("""
                {"file":"a.c","span":{"start":{"line":1,"column":4},"end":{"line":1,"column":8}},
                "context":{"status":"complete","reasonCodes":[]}}
                """,Map.class);
            adapter.write(List.of(location,location,Map.of("context","text")));
        }
        assertThat(mapper.readTree(out.toByteArray()).at("/0/context/highlights/0/endColumn").asInt()).isEqualTo(3);
        db.verifyComplete();
        }
    }
}
