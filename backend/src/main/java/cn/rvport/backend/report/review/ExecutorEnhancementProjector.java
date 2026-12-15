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
     *
     * @param baseResult kb-scanner 原产 scan-result.json（技能输入 schema 要求 scan/project/
     *                   diagnostics 等顶层键——真机教训：纯合成最小文档会被 --input-only 预检
     *                   以 INPUT_INVALID 拒绝）。null 时退回合成骨架（防御路径，技能仍会拒收）。
     */
    public static JsonNode project(List<ReviewItemSnapshot> items, ObjectMapper mapper, JsonNode baseResult) {
        ObjectNode root;
        if (baseResult != null && baseResult.isObject()) {
            root = baseResult.deepCopy();
        } else {
            root = mapper.createObjectNode();
            root.put("schemaVersion", "2.0");
        }
        ArrayNode findings = root.putArray("findings");
        var collected = new java.util.ArrayList<JsonNode>();
        for (var item : items) {
            if (!"SCANNER".equals(item.origin()) || !"KB_FINDING".equals(item.sourceType())) continue;
            var evidence = item.originalSnapshot().get("evidence");
            if (!(evidence instanceof Map<?, ?> evidenceMap)) continue;
            var finding = evidenceMap.get("finding");
            if (finding == null) continue;
            try {
                JsonNode v2 = mapper.readTree(mapper.writeValueAsString(finding));
                if (v2.isObject() && !v2.path("id").asText().isBlank()) {
                    collected.add(v2);
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                // 单条解析失败跳过（投影层不阻断；技能侧校验器为权威门禁）
            }
        }
        // 按 id 字典序输出（防御：旧版技能验证器带 stable-order 规则；新版已删，双兼容）
        collected.sort(java.util.Comparator.comparing(a -> a.path("id").asText()));
        for (JsonNode v2 : collected) findings.add(v2);
        // findings 以复核清单为准（继承排除等已由 manifest 决定）；summary 重算
        var summary = root.withObject("summary");
        summary.put("findings", findings.size());
        summary.put("countUnit", "finding");
        return root;
    }

    /** 兼容旧签名：无骨架的合成投影（技能 --input-only 会拒收，保留供既有测试与降级路径）。 */
    public static JsonNode project(List<ReviewItemSnapshot> items, ObjectMapper mapper) {
        return project(items, mapper, null);
    }
}
