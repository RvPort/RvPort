package cn.rvport.backend.kb.runtime;

import static org.assertj.core.api.Assertions.*;
import cn.rvport.backend.kb.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KbResultStreamTests {
    @TempDir Path directory;
    final UUID version=UUID.randomUUID();
    final ObjectMapper mapper=new ObjectMapper();
    final List<Map<KbWriteBatch.Target,List<Object[]>>> batches=new ArrayList<>();
    final KbWriteBatch batch=new KbWriteBatch(batches::add);
    final List<KbResultStream.Item> items=new ArrayList<>();
    final KbResultStream stream=new KbResultStream(mapper,(key,text)->text.replace("/private/",""),batch,version);

    @Test void consumesReorderedUtf8WithoutHoldingOccurrenceArray() throws Exception {
        var output=directory.resolve("scan.json");
        String line="""
                {"configuration":"debug","id":"o%1$d","kind":"call","location":{"file":"/private/a.c","span":{
                    "start":{"line":1,"column":1},"end":{"line":1,"column":9}}},"provenance":[{"producer":"test"}]}
                """;
        var values=new StringJoiner(",");
        for (int i=0;i<10000;i++) values.add(line.formatted(i));
        String large="😀汉".repeat(24000);
        Files.writeString(output,"""
            {"findings":[{"occurrences":[%s],"id":"a","primaryOccurrenceId":"o9999",
            "fact":{"symbol":"x","provenance":[{"kind":"code"}]},"extension":[null,true,false,[],{}],
            "conclusion":{"status":"unknown","description":"%s"},"evidenceChain":{"steps":[{"id":"a"}],
            "edges":[{"fromStepId":"a","toStepId":"a","id":"e"}],"primaryPath":["a"]}}],
            "diagnostics":[{"level":"info"}],"summary":{"findings":1},"schemaVersion":"2.0"}
            """.formatted(values,large));
        var result=stream.read(output,Files.size(output),finding->{
            assertThat(finding.occurrences()).hasSize(1);
            assertThat(finding.occurrences().getFirst().location().file()).isEqualTo("a.c");
            return null;
        },items::add);
        assertThat(result.findings()).isOne();
        assertThat(result.occurrences()).isEqualTo(10000);
        assertThat(result.diagnostics()).isOne();
        assertThat(result.batches()).isGreaterThan(20);
        assertThat(items.getFirst().hash()).hasSize(64);
        assertThat(mapper.readTree(output.toFile()).at("/findings/0/occurrences/9999/location/file").asText()).isEqualTo("a.c");
        var chunks=new StringBuilder();
        for (var rows:batches) {
            assertThat(rows.values().stream().mapToInt(List::size).sum()).isBetween(1,500);
            for(var part:rows.getOrDefault(KbWriteBatch.Target.TEXT,List.of())) {
                assertThat(part[6]).isEqualTo(KbEvidenceRows.hash((String)part[5]));
                chunks.append(part[5]);
            }
        }
        assertThat(chunks.toString()).isEqualTo(large);
    }

    @Test void rejectsMalformedOrOversizedSourcesAndCleansStage() throws Exception {
        var file=directory.resolve("result");
        for(String json:List.of("null","{}","{\"findings\":[", "{\"findings\":{}}","{\"findings\":[null]}",
                "{\"findings\":[],\"schemaVersion\":\"1.0\"}", "{\"findings\":[],\"schemaVersion\":\"2.0\"} 1",
                "{\"findings\":[],\"a\":1,\"a\":2}","{\"findings\":[{\"occurrences\":[1]}]}")) {
            Files.writeString(file,json);
            assertThatIOException().isThrownBy(()->stream.read(file,1000,f->null,items::add));
            assertThat(Files.readString(file)).isEqualTo(json);
        }
        assertThatThrownBy(()->stream.read(file,Files.size(file)-1,f->null,items::add))
            .isInstanceOf(KbResultStream.Limit.class);
        try(var paths=Files.list(directory)) {assertThat(paths.toList()).containsExactly(file);}
    }

    @Test void unlimitedFileStillChecksMembersAndDepth() throws Exception {
        Path file = directory.resolve("scan.json");
        String json = "{\"findings\":[],\"schemaVersion\":\"2.0\"}";
        Files.writeString(file,json);
        assertThat(stream.read(file,0,f -> null,items::add).findings()).isZero();
        assertThatIllegalArgumentException().isThrownBy(() -> stream.read(file,-1,f -> null,items::add));
        assertThatThrownBy(() -> stream.read(file,Files.size(file)-1,f -> null,items::add))
                .isInstanceOfSatisfying(KbResultStream.Limit.class,e -> assertThat(e.dimension).isEqualTo("FILE_BYTES"));
        Files.writeString(file, "{\"x\":" + "[".repeat(101) + "0" + "]".repeat(101) + "}");
        assertThatThrownBy(() -> stream.read(file,0,f -> null,items::add))
                .isInstanceOfSatisfying(KbResultStream.Limit.class,e -> assertThat(e.dimension).isEqualTo("DEPTH"));
        Files.writeString(file, "{\"x\":\"" + "a".repeat(4 * 1024 * 1024) + "\"}");
        assertThatThrownBy(() -> stream.read(file,0,f -> null,items::add))
                .isInstanceOfSatisfying(KbResultStream.Limit.class,e -> assertThat(e.dimension).isEqualTo("MEMBER_BYTES"));
    }

    @Test void verifiesGrowthDuringRead() throws Exception {
        try(var input=KbResultStream.bounded(new ByteArrayInputStream(new byte[]{1,2,3}),2)) {
            assertThat(input.read()).isOne();
            assertThat(input.read(new byte[1])).isOne();
            assertThatThrownBy(input::read).isInstanceOfSatisfying(KbResultStream.Limit.class,e->{
                assertThat(e.actual).isEqualTo(3);assertThat(e.maximum).isEqualTo(2);
                assertThat(e.dimension).isEqualTo("READ_BYTES");
            });
        }
        try(var empty=KbResultStream.bounded(InputStream.nullInputStream(),1)) {assertThat(empty.read()).isEqualTo(-1);}
    }
}
