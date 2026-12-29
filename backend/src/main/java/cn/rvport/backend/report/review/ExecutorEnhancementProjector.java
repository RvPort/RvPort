package cn.rvport.backend.report.review;

import cn.rvport.backend.kb.KbEvidenceReader;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** 执行器输入只包含本次报告选中的 KB 条目，保留原产物的顶层字段。 */
public final class ExecutorEnhancementProjector {
    private ExecutorEnhancementProjector() {}

    public static ObjectNode skeleton(InputStream input, ObjectMapper mapper) throws IOException {
        var root = mapper.createObjectNode();
        try (var parser = mapper.getFactory().createParser(input)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new IOException("KB_SCAN_RESULT_INVALID");
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                parser.nextToken();
                if (List.of("findings","steps","edges","files","extensions").contains(field)) parser.skipChildren();
                else if ("diagnostics".equals(field)) {
                    parser.skipChildren();
                    root.putArray(field);
                }
                else root.set(field, mapper.readTree(parser));
            }
        }
        return root;
    }

    private static Map<?, ?> evidence(ReviewItemSnapshot item) {
        return item.originalSnapshot().get("evidence") instanceof Map<?, ?> map ? map : Map.of();
    }

    // 读写使用同一个扫描器 ID，避免将报告条目 UUID 或数据库 finding UUID 当成技能返回的 ID。
    static String findingId(ReviewItemSnapshot item) {
        if (!"SCANNER".equals(item.origin()) || !"KB_FINDING".equals(item.sourceType())) return "";
        var evidence = evidence(item);
        if (ReportSnapshotStore.reference(item.originalSnapshot()) != null) {
            if (evidence.get("scannerFindingId") instanceof String id && !id.isBlank()) return id;
            throw new IllegalStateException("REPORT_KB_FINDING_ID_MISSING");
        }
        return evidence.get("finding") instanceof Map<?, ?> finding && finding.get("id") instanceof String id ? id : "";
    }

    private static List<ReviewItemSnapshot> selected(List<ReviewItemSnapshot> items) {
        return items.stream().filter(item -> !findingId(item).isBlank())
                .sorted(Comparator.comparing(ExecutorEnhancementProjector::findingId)).toList();
    }

    static ObjectNode header(JsonNode base, ObjectMapper mapper, int count) {
        var root = mapper.createObjectNode();
        if (base instanceof ObjectNode object) root.setAll(object);
        else root.put("schemaVersion", "2.0");
        root.remove("findings");
        if ("3.0".equals(root.path("schemaVersion").asText())) {
            root.put("schemaVersion","2.0");
            if (root.get("scan") instanceof ObjectNode scan) {
                var copy=scan.deepCopy();
                copy.remove("sourceManifestSha256");
                root.set("scan",copy);
            }
        }
        var summary = root.path("summary") instanceof ObjectNode value ? value.deepCopy() : mapper.createObjectNode();
        summary.put("findings", count);
        summary.put("countUnit", "finding");
        root.set("summary", summary);
        return root;
    }

    /** 固定版本只在写执行器输入时逐项恢复，避免将分页证据转成整份报告的内存树。 */
    static int write(List<ReviewItemSnapshot> items, ObjectMapper mapper, JsonNode base,
            KbEvidenceReader reader, Path target) throws IOException {
        return write(items,mapper,base,reader,target,null,null);
    }

    static int write(List<ReviewItemSnapshot> items, ObjectMapper mapper, JsonNode base,
            KbEvidenceReader reader, Path target, ReportSourcePreparation.Prepared prepared,
            ReviewBatchPlan plan) throws IOException {
        var selected = selected(items);
        var root = header(base, mapper, selected.size());
        cn.rvport.backend.kb.KbSkillWriter adapter=null;
        java.util.UUID pinned=null;
        try (var stream = new java.io.FileOutputStream(target.toFile());
             var output = mapper.getFactory().createGenerator(stream)) {
            output.writeStartObject();
            for (var entry : root.properties()) output.writeObjectField(entry.getKey(), entry.getValue());
            output.writeArrayFieldStart("findings");
            output.flush();
            long start = stream.getChannel().position();
            for (var item : selected) {
                var version = ReportSnapshotStore.reference(item.originalSnapshot());
                Map<?, ?> finding;
                if (version == null) {
                    finding = (Map<?, ?>) evidence(item).get("finding");
                    output.writeObject(finding);
                } else {
                    finding = reader.reconstruct(version, item.sourceRefId(),false);
                    if (!findingId(item).equals(finding.get("id"))) throw new IOException("REPORT_KB_FINDING_ID_MISMATCH");
                    if ("3.0".equals(evidence(item).get("schemaVersion")) || base!=null && "3.0".equals(base.path("schemaVersion").asText())) {
                        if (base==null || !"3.0".equals(base.path("schemaVersion").asText())) throw new IOException("REPORT_KB_VERSION_MISMATCH");
                        if (!version.equals(pinned)) {
                            pinned=version;
                            adapter=new cn.rvport.backend.kb.KbSkillWriter(output,target.getParent().resolveSibling("source"),reader,version,
                                    path -> prepared!=null && prepared.special(path));
                        }
                        adapter.write(finding);
                    } else output.writeObject(finding);
                }
                if (plan != null) {
                    output.flush();
                    long end = stream.getChannel().position();
                    plan.append(item, finding, start, end);
                    start = end + 1; // 跳过紧凑 JSON 数组的逗号，批内仍原样复制。
                }
            }
            output.writeEndArray();
            output.writeEndObject();
        }
        return selected.size();
    }

    /** 仅供已内嵌完整 finding 的旧快照使用。 */
    public static JsonNode project(List<ReviewItemSnapshot> items, ObjectMapper mapper, JsonNode baseResult) {
        var selected = selected(items);
        var root = header(baseResult, mapper, selected.size());
        var findings = root.putArray("findings");
        for (var item : selected) {
            if (ReportSnapshotStore.reference(item.originalSnapshot()) != null)
                throw new IllegalStateException("REPORT_KB_EVIDENCE_READER_REQUIRED");
            findings.add(mapper.<JsonNode>valueToTree(evidence(item).get("finding")));
        }
        return root;
    }

    public static JsonNode project(List<ReviewItemSnapshot> items, ObjectMapper mapper) {
        return project(items, mapper, null);
    }
}
