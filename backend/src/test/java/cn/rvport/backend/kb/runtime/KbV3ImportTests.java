package cn.rvport.backend.kb.runtime;

import static org.assertj.core.api.Assertions.*;
import static cn.rvport.backend.kb.KbWriteBatch.Target.*;
import cn.rvport.backend.kb.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class KbV3ImportTests {
    @TempDir Path temp;
    private final Path fixtures=Path.of("src/test/resources/kb-v3");
    private final ObjectMapper mapper=new ObjectMapper();
    private final UUID version=UUID.randomUUID();
    private final List<Map<KbWriteBatch.Target,List<Object[]>>> parts=new ArrayList<>();
    private final KbWriteBatch batch=new KbWriteBatch(parts::add);
    private final KbResultStream stream=new KbResultStream(mapper,(k,v)->v.replace("secret/",""),batch,version);
    private Path source;

    @BeforeEach void setup() throws Exception {
        source=Files.copy(fixtures.resolve("v3.json"),temp.resolve("input"));
        stream.expected("3.0",fixtures.resolve("mini"));
    }

    @Test void vectors() throws Exception {
        for(var row:mapper.readTree(fixtures.resolve("jcs.json").toFile())) {
            assertThat(KbCanonical.encode(row.get("value"))).isEqualTo(row.get("jcs").asText());
            assertThat(KbCanonical.ref(row.get("kind").asText(),row.get("value"))).isEqualTo(row.get("ref").asText());
        }
        assertThat(KbCanonical.encode(TextNode.valueOf("\t\\\b\f\r\n\"\0"))).isEqualTo("\"\\t\\\\\\b\\f\\r\\n\\\"\\u0000\"");
        assertThatThrownBy(()->KbCanonical.encode(TextNode.valueOf("\uD800"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->KbCanonical.encode(LongNode.valueOf(1L<<53))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->KbCanonical.encode(DoubleNode.valueOf(Double.NaN))).isInstanceOf(IllegalArgumentException.class);
        assertThat(KbCanonical.encode(mapper.readTree("[true,null,2,1.25,0.000001]"))).isEqualTo("[true,null,2,1.25,0.000001]");
    }

    @Test void frozenVersion() throws Exception {
        var v2=mapper.readValue("{}",KbScanInput.class);
        assertThat(v2.schemaVersion()).isEqualTo("2.0");
        assertThat(mapper.readValue("{\"schemaVersion\":\"3.0\"}",KbScanInput.class).schemaVersion()).isEqualTo("3.0");
        assertThatThrownBy(()->mapper.readValue("{\"schemaVersion\":\"4.0\"}",KbScanInput.class)).isInstanceOf(IOException.class);
        assertThat(stream.expected("2.0",temp)).isSameAs(stream);
        assertThatThrownBy(()->stream.expected("1.0",temp)).isInstanceOf(IllegalArgumentException.class);
    }

    private KbResultStream.Result run() throws Exception {
        return stream.read(source,0,x->null,item->assertThat(item.count()).isOne());
    }
    private long rows(KbWriteBatch.Target key) {
        return parts.stream().mapToLong(x->x.getOrDefault(key,List.of()).size()).sum();
    }

    @Test void reorderedRealArtifact() throws Exception {
        ObjectNode input=(ObjectNode)mapper.readTree(source.toFile());
        for(String key:List.of("steps","files","edges","schemaVersion")) input.set(key,input.remove(key));
        input.putObject("extensions").putArray("test").add(1).add("secret/name");
        mapper.writeValue(source.toFile(),input);
        var result=run();
        assertThat(result.findings()).isEqualTo(5);
        assertThat(result.header().schemaVersion()).isEqualTo("3.0");
        assertThat(stream.manifest()).isEqualTo(input.at("/scan/sourceManifestSha256").asText());
        assertThat(stream.rawDigest()).hasSize(64);
        assertThat(rows(cn.rvport.backend.kb.KbWriteBatch.Target.FILE)).isEqualTo(2);
        assertThat(rows(DEFINITION)).isEqualTo(23);
        assertThat(rows(MEMBER)).isEqualTo(26);
        assertThat(rows(STEP_CHECK)).isPositive();
        assertThat(mapper.readTree(source.toFile()).at("/extensions/test/1").asText()).isEqualTo("name");
    }

    @Test void changedDefinitionRewritesAllRefs() throws Exception {
        String doc=Files.readString(source);
        var original=mapper.readTree(doc);
        ObjectNode entry=(ObjectNode)original.at("/steps/0");
        var value=(ObjectNode)entry.get("value");
        value.put("reason","secret/reason");
        value.putObject("extensions").putArray("org.rvport.kb-scanner.demo").add("secret/config");
        String ref=KbCanonical.ref("step",value);
        var steps=(ArrayNode)original.get("steps");
        List<JsonNode> order=new ArrayList<>();
        steps.forEach(order::add);
        String old=entry.get("ref").asText();
        entry.put("ref",ref);
        order.sort(Comparator.comparing(n->n.get("ref").asText()));
        steps.removeAll().addAll(order);
        Files.writeString(source,original.toString().replace(old,ref));
        run();
        String safe=Files.readString(source);
        assertThat(safe).doesNotContain("secret/",ref);
        assertThat(rows(MEMBER)).isEqualTo(26);
        var ordered=new ArrayList<String>();
        mapper.readTree(safe).get("steps").forEach(node->ordered.add(node.get("ref").asText()));
        assertThat(ordered).isSorted().doesNotHaveDuplicates();
        try(var files=Files.list(temp)) { assertThat(files.toList()).containsExactly(source); }
        for (var item:mapper.readTree(safe).get("steps"))
            assertThat(item.get("ref").asText()).isEqualTo(KbCanonical.ref("step",item.get("value")));
    }

    @Test void rejectsBrokenContractBeforeReplacement() throws Exception {
        List<Consumer<ObjectNode>> changes=List.of(
            r->r.remove("steps"),r->r.put("unknown",true),r->r.put("schemaVersion","2.0"),
            r->((ObjectNode)r.at("/files/0")).put("file","../unsafe"),
            r->((ObjectNode)r.at("/files/0")).put("file","missing"),
            r->((ObjectNode)r.at("/files/0")).put("file","secret/a"),
            r->((ObjectNode)r.at("/files/0")).put("sha256","bad"),
            r->((ObjectNode)r.at("/files/0")).put("bytes",-1),
            r->((ObjectNode)r.at("/steps/0/value")).put("id","wrong"),
            r->((ArrayNode)r.get("steps")).add(r.at("/steps/0")),
            r->((ObjectNode)r.at("/findings/0/evidenceChain")).put("rootStepId","wrong"),
            r->((ArrayNode)r.at("/findings/0/evidenceChain/edgeRefs")).add("s:"+"a".repeat(64)),
            r->((ObjectNode)r.at("/findings/0/fact/primaryLocation/span/start")).put("column",0),
            r->((ObjectNode)r.at("/findings/0/fact/primaryLocation/context")).put("lines","leak"),
            r->((ObjectNode)r.at("/scan")).put("sourceManifestSha256","tampered"));
        for (var change:changes) {
            var data=(ObjectNode)mapper.readTree(fixtures.resolve("v3.json").toFile());
            change.accept(data);
            Files.writeString(source,data.toString());
            var invalid=new KbResultStream(mapper,(k,v)->v.replace("secret/",""),batch,version)
                    .expected("3.0",fixtures.resolve("mini"));
            assertThatThrownBy(()->invalid.read(source,0,x->null,x->{})).isInstanceOf(IOException.class);
            assertThat(Files.readString(source)).isEqualTo(data.toString());
        }
    }

    @Test void rejectsWrongTypesAndNonCanonicalFileNames() throws Exception {
        for(String name:List.of("","foo//a","./foo","/tmp/file","c:/test","a\\b","a\0b","foo/./a")) {
            var data=mapper.readTree(fixtures.resolve("v3.json").toFile());
            ((ObjectNode)data.at("/files/0")).put("file",name);
            Files.writeString(source,data.toString());
            var importer=new KbResultStream(mapper,(k,v)->v,batch,version).expected("3.0",fixtures.resolve("mini"));
            assertThatThrownBy(()->importer.read(source,0,x->null,x->{})).isInstanceOf(IOException.class);
        }
        for (String invalid:List.of("1.5","9223372036854775808","null","false")) {
            var data=mapper.readTree(fixtures.resolve("v3.json").toFile());
            ((ObjectNode)data.at("/files/0")).set("bytes",mapper.readTree(invalid));
            Files.writeString(source,data.toString());
            var importer=new KbResultStream(mapper,(k,v)->v,batch,version).expected("3.0",fixtures.resolve("mini"));
            assertThatThrownBy(()->importer.read(source,0,x->null,x->{})).isInstanceOf(IOException.class);
        }
        var point=(ObjectNode)mapper.readTree(fixtures.resolve("v3.json").toFile()).at("/findings/0/fact/primaryLocation");
        ((ObjectNode)point.at("/span/end")).put("line",100);
        assertThatCode(()->KbV3Import.location(point)).doesNotThrowAnyException();
        ((ObjectNode)point.at("/span/start")).put("line",101);
        assertThatThrownBy(()->KbV3Import.location(point)).isInstanceOf(IOException.class);
        ((ObjectNode)point.at("/span/start")).put("line","10");
        assertThatThrownBy(()->KbV3Import.location(point)).isInstanceOf(IOException.class);
        ((ObjectNode)point.get("context")).put("reasonCodes",true);
        assertThatThrownBy(()->KbV3Import.location(point)).isInstanceOf(IOException.class);
    }

    @Test void streamsLargeDiagnosticInBothFormats() throws Exception {
        for(String schema:List.of("3.0","2.0")) {
            var input=(ObjectNode)mapper.readTree(fixtures.resolve("v"+schema.charAt(0)+".json").toFile());
            var list=input.putArray("diagnostics");
            var big=list.addObject();
            big.put("code","graph.unresolved-macro");
            var refs=big.putArray("refs");
            for(int i=0;i<30000;i++) refs.addObject().put("id","secret/id-"+i).put("kind","relation");
            big.putArray("findingIds").add("secret/finding");
            big.put("count",30000);
            var small=list.addObject().put("code","test");
            small.putArray("refs").add("secret/first");
            mapper.writeValue(source.toFile(),input);
            var result=new KbResultStream(mapper,(k,v)->v.replace("secret/",""),batch,version)
                    .expected(schema,fixtures.resolve("mini")).read(source,0,x->null,item->{});
            assertThat(result.diagnostics()).isEqualTo(2);
            assertThat(result.header().diagnostics()).hasSize(1);
            var archive=mapper.readTree(source.toFile()).path("diagnostics");
            assertThat(archive.at("/0/refs").size()).isEqualTo(30000);
            assertThat(archive.at("/0/refs/29999/id").asText()).isEqualTo("id-29999");
            assertThat(archive.at("/0/findingIds/0").asText()).isEqualTo("finding");
            assertThat(archive.at("/1/refs/0").asText()).isEqualTo("first");
        }
    }

    @Test void stillRejectsSingleOversizeRefWithoutReplacingSource() throws Exception {
        var input=(ObjectNode)mapper.readTree(source.toFile());
        input.putArray("diagnostics").addObject().putArray("refs").add("a".repeat(4194305));
        mapper.writeValue(source.toFile(),input);
        assertThatThrownBy(this::run).isInstanceOf(KbResultStream.Limit.class);
        assertThat(mapper.readTree(source.toFile())).isEqualTo(input);
    }


    @Test void onlySmallEarlyDiagnosticsBecomePreviews() throws Exception {
        var input=(ObjectNode)mapper.readTree(source.toFile());
        var list=input.putArray("diagnostics");
        list.addObject().put("message","x".repeat(2048));
        for(int i=1;i<=11;i++) list.addObject().put("code","d"+i).putArray("reasonCodes").add("unknown");
        mapper.writeValue(source.toFile(),input);
        var result=run();
        assertThat(result.diagnostics()).isEqualTo(12);
        assertThat(result.header().diagnostics()).hasSize(9);
        assertThat(result.header().diagnostics().getLast()).containsEntry("code","d9");
        assertThat(mapper.readTree(source.toFile()).path("diagnostics")).isEqualTo(list);
    }

    @Test void malformedDiagnosticShapeRejectedEvenBeyondPreview() throws Exception {
        var input=(ObjectNode)mapper.readTree(source.toFile());
        var list=input.putArray("diagnostics");
        for(int i=0;i<11;i++) list.addObject().put("code","safe");
        list.add(123);
        mapper.writeValue(source.toFile(),input);
        assertThatThrownBy(this::run).hasMessage("KB_SCAN_RESULT_INVALID");
        input.putArray("diagnostics").addObject().put("refs",123);
        mapper.writeValue(source.toFile(),input);
        assertThatThrownBy(this::run).hasMessage("KB_SCAN_RESULT_INVALID");
        input.put("diagnostics",123);
        mapper.writeValue(source.toFile(),input);
        assertThatThrownBy(this::run).hasMessage("KB_SCAN_RESULT_INVALID");
    }

}
