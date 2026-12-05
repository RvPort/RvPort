package cn.rvport.backend.ai.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * pi --mode json 事件流（ndjson）解析器（方案④：token 级实时流）。
 *
 * <p>将 pi 输出的每行 JSON 事件转换为用户可读的任务日志行：
 * <ul>
 *   <li>message_update 的 assistantMessageEvent.type=text_delta → 逐 token 文本（打字机）</li>
 *   <li>tool_execution_start/end → 工具动作行（图标 + 工具名 + 关键参数）</li>
 *   <li>agent_end → 迁移收尾行</li>
 *   <li>其余事件（session / turn_* / compaction_* / queue_update 等）→ 忽略（避免噪声）</li>
 * </ul>
 *
 * <p>解析失败（非法 JSON / 未知结构）返回 null——事件流解析尽力而为，
 * 不中断执行（主职责仍是 migration_result.json 文件通道）。
 */
public final class PiEventStreamParser {

    /** 工具名 → 用户可读动作（参照迁移助手窗口的动作映射）。 */
    private static final Map<String, String> TOOL_ACTIONS = Map.ofEntries(
            Map.entry("read", "📖 读取文件"),
            Map.entry("write", "💾 写入文件"),
            Map.entry("edit", "📝 编辑文件"),
            Map.entry("bash", "⚙️ 执行命令"),
            Map.entry("list_directory", "📂 查看目录"),
            Map.entry("glob", "🔍 全局匹配")
    );

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PiEventStreamParser() {
    }

    /** 解析结果：用户可见行（可能多条，如 message_end 携带完整文本摘要）与事件类型。 */
    public record Parsed(String type, List<String> lines) {
        public static Parsed of(String type, String... lines) {
            return new Parsed(type, List.of(lines));
        }
    }

    /** 解析一行 ndjson 事件；不可解析/无用户可见内容时返回 null。 */
    public static Parsed parse(String line) {
        if (line == null || line.isBlank()) return null;
        JsonNode node;
        try {
            node = MAPPER.readTree(line);
        } catch (Exception malformed) {
            return null;
        }
        String type = node.path("type").asText("");
        return switch (type) {
            case "message_update" -> parseMessageUpdate(node);
            case "toolcall_start" -> parseToolcallStart(node);
            case "tool_execution_start" -> parseToolStart(node);
            case "tool_execution_end" -> parseToolEnd(node);
            case "agent_end" -> Parsed.of("agent_end", "🤖 迁移执行收尾");
            default -> null;
        };
    }

    /** 模型发起工具调用：转为可读动作行（toolcall_delta 碎片不转发，落全量日志）。 */
    private static Parsed parseToolcallStart(JsonNode node) {
        JsonNode partial = node.path("partial");
        JsonNode firstContent = partial.path("content").path(0);
        String text = firstContent.path("text").asText("");
        if (text.isBlank()) return null;
        return Parsed.of("toolcall_start", "🤖 " + truncate(text, 120));
    }

    /** token 流：text_delta 事件逐 token 输出（打字机数据源）。 */
    private static Parsed parseMessageUpdate(JsonNode node) {
        JsonNode streamEvent = node.path("assistantMessageEvent");
        String eventType = streamEvent.path("type").asText("");
        if ("text_delta".equals(eventType)) {
            String delta = streamEvent.path("delta").asText("");
            if (!delta.isEmpty()) {
                return Parsed.of("text_delta", delta);
            }
        }
        return null;
    }

    private static Parsed parseToolStart(JsonNode node) {
        String toolName = node.path("toolName").asText("");
        String action = TOOL_ACTIONS.getOrDefault(toolName, "🛠️ " + toolName);
        JsonNode args = node.path("args");
        String detail = args.path("path").asText(args.path("file_path").asText(args.path("command").asText("")));
        return Parsed.of("tool_start", detail.isEmpty() ? action : action + "：" + detail);
    }

    private static Parsed parseToolEnd(JsonNode node) {
        if (node.path("isError").asBoolean(false)) {
            String result = node.path("result").asText("");
            return Parsed.of("tool_error", "⚠️ 工具执行失败：" + truncate(result, 160));
        }
        return null;
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    /** 便捷方法：解析多行 ndjson，返回全部用户可见行（保持顺序）。 */
    public static List<String> parseAll(List<String> lines) {
        List<String> result = new ArrayList<>();
        for (String line : lines) {
            Parsed parsed = parse(line);
            if (parsed != null) result.addAll(parsed.lines());
        }
        return result;
    }
}
