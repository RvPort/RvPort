package cn.rvport.backend.ai.migration;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PiEventStreamParserTests {

    @Test
    void textDeltaBecomesTokenLine() {
        var parsed = PiEventStreamParser.parse(
                "{\"type\":\"message_update\",\"message\":{},\"assistantMessageEvent\":{\"type\":\"text_delta\",\"delta\":\"Hello\"}}");
        assertThat(parsed).isNotNull();
        assertThat(parsed.type()).isEqualTo("text_delta");
        assertThat(parsed.lines()).containsExactly("Hello");
    }

    @Test
    void toolExecutionStartBecomesFriendlyActionLine() {
        var parsed = PiEventStreamParser.parse(
                "{\"type\":\"tool_execution_start\",\"toolCallId\":\"t1\",\"toolName\":\"read\",\"args\":{\"path\":\"/app/source/src/a.c\"}}");
        assertThat(parsed).isNotNull();
        assertThat(parsed.lines()).containsExactly("📖 读取文件：/app/source/src/a.c");
    }

    @Test
    void unknownToolFallsBackToToolName() {
        var parsed = PiEventStreamParser.parse(
                "{\"type\":\"tool_execution_start\",\"toolCallId\":\"t2\",\"toolName\":\"future_tool\",\"args\":{}}");
        assertThat(parsed.lines()).containsExactly("🛠️ future_tool");
    }

    @Test
    void toolcallStartBecomesModelActionLine() {
        var parsed = PiEventStreamParser.parse(
                "{\"type\":\"toolcall_start\",\"partial\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"Now I will fix the CRC32 implementation\"}]}}");
        assertThat(parsed).isNotNull();
        assertThat(parsed.lines().get(0)).startsWith("🤖 ");
        assertThat(parsed.lines().get(0)).contains("CRC32");
    }

    @Test
    void toolcallStartWithBlankTextIsSkipped() {
        assertThat(PiEventStreamParser.parse(
                "{\"type\":\"toolcall_start\",\"partial\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"\"]}}"))
                .isNull();
    }

    @Test
    void toolExecutionErrorBecomesWarningLine() {
        var parsed = PiEventStreamParser.parse(
                "{\"type\":\"tool_execution_end\",\"toolCallId\":\"t3\",\"toolName\":\"bash\",\"result\":\"boom\",\"isError\":true}");
        assertThat(parsed).isNotNull();
        assertThat(parsed.type()).isEqualTo("tool_error");
        assertThat(parsed.lines().get(0)).contains("boom");
    }

    @Test
    void successfulToolEndYieldsNoLine() {
        assertThat(PiEventStreamParser.parse(
                "{\"type\":\"tool_execution_end\",\"toolCallId\":\"t4\",\"toolName\":\"read\",\"result\":\"ok\",\"isError\":false}"))
                .isNull();
    }

    @Test
    void agentEndBecomesFinishLine() {
        var parsed = PiEventStreamParser.parse("{\"type\":\"agent_end\",\"messages\":[]}");
        assertThat(parsed.lines()).containsExactly("🤖 迁移执行收尾");
    }

    @Test
    void noiseEventsAreIgnored() {
        assertThat(PiEventStreamParser.parse("{\"type\":\"session\",\"version\":3}")).isNull();
        assertThat(PiEventStreamParser.parse("{\"type\":\"turn_start\"}")).isNull();
        assertThat(PiEventStreamParser.parse("{\"type\":\"compaction_start\",\"reason\":\"manual\"}")).isNull();
        assertThat(PiEventStreamParser.parse("{\"type\":\"queue_update\",\"steering\":[],\"followUp\":[]}")).isNull();
    }

    @Test
    void malformedAndBlankLinesAreNull() {
        assertThat(PiEventStreamParser.parse("not json")).isNull();
        assertThat(PiEventStreamParser.parse("")).isNull();
        assertThat(PiEventStreamParser.parse(null)).isNull();
    }

    @Test
    void parseAllPreservesOrderAndSkipsNulls() {
        var lines = PiEventStreamParser.parseAll(List.of(
                "{\"type\":\"agent_start\"}",
                "{\"type\":\"message_update\",\"assistantMessageEvent\":{\"type\":\"text_delta\",\"delta\":\"abc\"}}",
                "garbage",
                "{\"type\":\"tool_execution_start\",\"toolCallId\":\"t\",\"toolName\":\"write\",\"args\":{\"path\":\"x.c\"}}",
                "{\"type\":\"agent_end\"}"));
        assertThat(lines).containsExactly("abc", "💾 写入文件：x.c", "🤖 迁移执行收尾");
    }
}
