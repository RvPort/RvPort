package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;

/** 执行器增强改道的输入投影：REPORT_AI_REVIEW manifest 条目 → v2 scan-result.json（技能输入）。 */
public final class ExecutorEnhancementProjector {

    private ExecutorEnhancementProjector() {
    }

    /**
     * SCANNER 条目的 originalSnapshot.evidence.finding 内嵌完整 v2 finding（入库时原样保留）。
     * 非 KB_FINDING/非 SCANNER 条目跳过；v2 finding 缺失的条目跳过（防御）。
     */
    public static JsonNode project(List<ReviewItemSnapshot> items, ObjectMapper mapper) {
        ObjectNode root = mapper.createObjectNode();
        root.put("schemaVersion", "2.0");
        ArrayNode findings = root.putArray("findings");
        for (var item : items) {
            if (!"SCANNER".equals(item.origin()) || !"KB_FINDING".equals(item.sourceType())) continue;
            var evidence = item.originalSnapshot().get("evidence");
            if (!(evidence instanceof Map<?, ?> evidenceMap)) continue;
            var finding = evidenceMap.get("finding");
            if (finding == null) continue;
            try {
                JsonNode v2 = mapper.readTree(mapper.writeValueAsString(finding));
                if (v2.isObject() && !v2.path("id").asText().isBlank()) {
                    findings.add(v2);
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                // 单条解析失败跳过（投影层不阻断；技能侧校验器为权威门禁）
            }
        }
        // summary 最小形态（技能校验器 --input-only 要求 summary 存在；重算由技能负责）
        var summary = root.putObject("summary");
        summary.put("findings", findings.size());
        summary.put("countUnit", "finding");
        return root;
    }
}
