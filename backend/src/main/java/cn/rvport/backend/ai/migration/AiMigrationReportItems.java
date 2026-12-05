package cn.rvport.backend.ai.migration;

import cn.rvport.backend.kb.FindingView;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 报告条目 → 迁移投影的输入适配（change add-migration-report-loop 任务 1.1；一比一投影改造 2026-12-03）。
 *
 * <p>迁移输入源从 KB 扫描 findings 切换为当前评估报告的全部条目。报告条目经
 * {@code ReviewWorkspaceRepository.items(reportId)} 读出为 {@code Map}（camelCase 键），
 * 本适配器将其还原为投影器消费的 {@link FindingView} 形态。
 *
 * <p>语义（spec：人工复核是唯一过滤器，一比一投影）：
 * <ul>
 *   <li>{@code review_state='EXCLUDED'}（人工明确排除）是唯一业务过滤；</li>
 *   <li>其余全部条目（SCANNER 与 MANUAL、含 TO_FIX/无路径）一比一放行；</li>
 *   <li>全部条目以自身 UUID 为唯一身份：无条件覆写 {@code evidence.scannerFindingId = 条目 id}
 *       （回写匹配键），并注入 {@code evidence.sourceType} 供投影器 uncertain 标记；</li>
 *   <li>report_review_items.id 即条目身份——适配层保证每条产出的
 *       evidence.scannerFindingId 非空（脏数据缺失时投影器回退确定性键），供 MigrationStatusWriter 回写定位。</li>
 * </ul>
 */
final class AiMigrationReportItems {

    private AiMigrationReportItems() {
    }

    /** 适配结果：可投影 findings + 跳过的条目（无文件路径等无法定位的条目）。 */
    record Adapted(List<FindingView> findings, List<String> skippedManual) {
    }

    static Adapted adapt(List<Map<String, Object>> reportItems) {
        List<FindingView> findings = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (Map<String, Object> item : reportItems) {
            String origin = text(item.get("origin"));
            // 人工复核是唯一过滤器（spec §3）：EXCLUDED = 人工明确排除，不进迁移；
            // PENDING_REVIEW/TO_FIX 在报告确认门禁下不复存在（confirm 要求 pendingReviewCount==0）。
            if ("EXCLUDED".equals(text(item.get("reviewState")))) {
                skipped.add(text(item.get("title")));
                continue;
            }
            Map<String, Object> original = map(item.get("originalSnapshot"));
            Map<String, Object> evidence = map(original.get("evidence"));
            // 条目自身 UUID（report_review_items.id）：所有条目类型的唯一身份与回写匹配键
            String itemId = text(item.get("id"));
            if (!"MANUAL".equals(origin) && !"SCANNER".equals(origin)) {
                skipped.add(text(item.get("title")));
                continue;
            }
            // 无条件覆写 scannerFindingId := 条目 UUID（不能 putIfAbsent：快照工厂按 DB UUID 去重，
            // 两条共享 stable id 会产出重复条目 id，被结果校验以重复 id 拒掉整个运行）。
            // 覆写只发生在内存对象，DB 快照中的 stable id 原样保留可追溯。
            Map<String, Object> synthEvidence = new LinkedHashMap<>(evidence);
            synthEvidence.put("scannerFindingId", itemId);
            synthEvidence.put("sourceType", text(item.get("sourceType")));
            if ("MANUAL".equals(origin)) {
                String filePath = text(original.get("filePath")) != null
                        ? text(original.get("filePath"))
                        : text(item.get("relativePath"));
                synthEvidence.putIfAbsent("factKind", "manual");
                findings.add(toManualFinding(item, original, copyOf(synthEvidence), filePath));
            } else {
                findings.add(toFinding(item, original, copyOf(synthEvidence)));
            }
        }
        return new Adapted(List.copyOf(findings), List.copyOf(skipped));
    }

    /** SCANNER 条目 → FindingView（原有逻辑，不改）。 */
    private static FindingView toFinding(Map<String, Object> item, Map<String, Object> original,
            Map<String, Object> evidence) {
        UUID id = uuid(item.get("id"));
        return new FindingView(
                id,
                uuid(item.get("projectId")),
                uuid(original.get("scanRunId")),
                uuid(original.get("sourceRevisionId")),
                text(original.get("ruleId")),
                text(original.get("category")),
                text(original.get("severity")),
                text(original.get("title")),
                text(original.get("description")),
                text(item.get("relativePath")),
                integer(item.get("startLine")),
                integer(item.get("endLine")),
                text(evidence.get("symbol")) != null ? text(evidence.get("symbol")) : text(original.get("symbol")),
                evidence,
                text(original.get("suggestion")),
                text(original.get("fingerprint")),
                text(original.get("status")),
                null);
    }

    /**
     * MANUAL 条目 → FindingView。
     * scannerFindingId 合成为条目自身 UUID（MigrationStatusWriter 回写匹配键）。
     */
    private static FindingView toManualFinding(Map<String, Object> item, Map<String, Object> original,
            Map<String, Object> evidence, String filePath) {
        UUID itemId = uuid(item.get("id"));
        return new FindingView(
                itemId,
                uuid(item.get("projectId")),
                null,
                uuid(original.get("sourceRevisionId")),
                "MANUAL",
                "manual",
                text(original.get("severity")) != null ? text(original.get("severity")) : "MEDIUM",
                text(item.get("title")),
                text(original.get("description")),
                filePath,
                integer(original.get("lineStart")),
                integer(original.get("lineEnd")),
                null,
                evidence,
                text(original.get("suggestion")),
                itemId == null ? null : itemId.toString(),
                "OPEN",
                null);
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    private static Integer integer(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    private static UUID uuid(Object value) {
        return value == null ? null : UUID.fromString(value.toString());
    }

    /** evidence 复制为不可变 Map；null 值（脏数据覆写路径）转 HashMap 以容忍。 */
    private static Map<String, Object> copyOf(Map<String, Object> evidence) {
        try {
            return Map.copyOf(evidence);
        } catch (NullPointerException ex) {
            return java.util.Collections.unmodifiableMap(new java.util.HashMap<>(evidence));
        }
    }

    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> raw
                ? (Map<String, Object>) raw
                : Map.of();
    }
}
