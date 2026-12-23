package cn.rvport.backend.ai.enhancement;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class EnhancementStreamTests {
    @TempDir Path directory;
    @Test void projectionAndCountersIgnoreEvidenceBodies() throws Exception {
        var file=directory.resolve("output.json");
        Files.writeString(file,"""
           {"findings":[{"id":"one","evidenceChain":{"steps":[1]},"extensions":{"other":{},
           "org.rvport.kb-scanner.enhance-review":{"verdict":"not_needed","note":"说明","ignore":[]}}},
           {"id":"two"}],"schemaVersion":"2.0","other":[]}
           """);
        var mapper=new ObjectMapper();
        var data=EnhancementStream.read(file,mapper,true);
        assertThat(data.total()).isEqualTo(2);
        assertThat(data.reviewed()).isOne();
        assertThat(data.projection().toString()).contains("说明","two").doesNotContain("ignore","steps");
        assertThat(EnhancementStream.read(file,mapper,false).projection().get("findings")).isEmpty();
        for(String invalid:new String[]{"[]","not-json","{}","{\"schemaVersion\":\"3.0\"}",
                "{\"schemaVersion\":\"2.0\",\"findings\":[null]}","{\"findings\":[{\"id\":\""+"x".repeat(70000)+"\"}]}"}) {
            Files.writeString(file,invalid);
            assertThatThrownBy(()->EnhancementStream.read(file,mapper,true)).isInstanceOf(IOException.class);
        }
    }

    @Test void rejectsTrailingDocumentsAndSkipsUnknownExtensionPayloads() throws IOException {
        Path file=directory.resolve("enhanced.json");
        var mapper=new ObjectMapper();
        Files.writeString(file,"""
            {"schemaVersion":"2.0","findings":[{"id":77,"extensions":[]},{"id":"one","extensions":{"other":[123]}},
             {"id":"two","extensions":{"org.rvport.kb-scanner.enhance-review":{"note":null,"reason_category":"abi","metadata":"ignored"}}}]}
            """);
        var result=EnhancementStream.read(file,mapper,true);
        assertThat(result.total()).isEqualTo(3);
        assertThat(result.reviewed()).isEqualTo(1);
        assertThat(result.projection().toString()).contains("abi").doesNotContain("metadata","other","77");
        Files.writeString(file,"{}",StandardOpenOption.APPEND);
        assertThatThrownBy(()->EnhancementStream.read(file,mapper,false)).isInstanceOf(IOException.class);
    }
}
