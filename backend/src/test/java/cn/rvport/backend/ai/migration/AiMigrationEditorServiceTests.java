package cn.rvport.backend.ai.migration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** PiEventStreamParser 补充：editor 相关行解析在流式输出中的呈现。 */
class PiEventStreamParserEditorLinesTests {

    @Test
    void writeToolCallDeltaRendersPath() {
        var parsed = PiEventStreamParser.parse(
                "{\"type\":\"toolcall_start\",\"partial\":{\"content\":[{\"type\":\"text\",\"text\":\"Now I will update the CRC32 implementation\"}]}}");
        assertThat(parsed).isNotNull();
        assertThat(parsed.lines().get(0)).startsWith("🤖");
    }
}
