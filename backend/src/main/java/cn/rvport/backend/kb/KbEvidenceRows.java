package cn.rvport.backend.kb;

import static cn.rvport.backend.kb.KbWriteBatch.Target.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** 仅在单条发现内部复用完全相等的位置属性。位置身份、顺序和编译配置始终逐行保存。 */
public final class KbEvidenceRows {
    private final UUID version;
    private final UUID finding;
    private final KbWriteBatch batch;
    private long next;
    private long templateSeq;
    private JsonNode template;
    private int position;

    public KbEvidenceRows(UUID version, UUID finding, KbWriteBatch batch) {
        this.version = version;
        this.finding = finding;
        this.batch = batch;
    }

    public void definition(String section, String key, JsonNode value) {
        batch.add(DEFINITION,version,section,key,next);
        entity("DICT_"+section,null,"DICTIONARY",next,value);
    }

    public void member(String section, int ordinal, String ref) {
        long seq = next++;
        batch.add(ENTITY,version,finding,seq,section,section.toLowerCase(Locale.ROOT),seq,"CHAIN",
                finding.toString(),null,ordinal,null,null,null,null,null,null,null,null,null,null,null);
        batch.add(MEMBER,version,finding,seq,section,ref,ordinal);
    }

    public void check(String role, JsonNode id, int ordinal) {
        if (!id.isTextual() || id.asText().isBlank()) throw new IllegalArgumentException("KB_STEP_ID_INVALID");
        batch.add(STEP_CHECK,version,finding,role,id.asText(),ordinal);
    }

    public void entity(String section, String field, String owner, long ordinal, JsonNode item) {
        long seq = next++;
        String local = text(item,"id");
        String config = text(item,"configuration");
        JsonNode location = item.path("location");
        if (location.isMissingNode()) location = item.path("primaryLocation");
        if (section.equals("DICT_STEPS")) location = item.path("source");
        var span = location.path("span");
        var start = span.path("start");
        var end = span.path("end");
        JsonNode value = item;
        long reference = seq;
        if ("OCCURRENCES".equals(section) && local != null && config != null && config.length() <= 16384) {
            ObjectNode residual = ((ObjectNode)item).deepCopy();
            residual.remove(List.of("id", "configuration"));
            value = residual;
            if (value.equals(template)) reference = templateSeq;
            else {
                templateSeq = seq;
                template = residual;
            }
        }
        batch.add(ENTITY,version,finding,seq,section,field,reference,owner,
                local == null ? finding.toString() : local,local,ordinal,text(location,"file"),
                number(start,"line"),number(start,"column"),number(end,"line"),number(end,"column"),
                text(item,"kind"),text(item,"status"),text(item,"selectionStatus"),
                config != null && config.length() > 16384 ? null : config,text(item,"fromStepId"),text(item,"toStepId"));
        if (reference == seq) {
            position = 0;
            property(seq,null,null,section,value);
        }
    }

    private static String text(JsonNode node,String key) { return node.path(key).textValue(); }
    private static Integer number(JsonNode node,String key) {
        return node.path(key).isIntegralNumber() ? node.path(key).intValue() : null;
    }

    private void property(long seq, Integer parent, String name, String section, JsonNode node) {
        int index = position++;
        String value = node.isContainerNode() || node.isNull() ? null : node.asText();
        boolean large = value != null && value.getBytes(StandardCharsets.UTF_8).length > 65536;
        batch.add(VALUE,version,finding,seq,index,parent,section,name,node.getNodeType().name(),large ? null : value);
        if (large) {
            int chunk = 0;
            for (int offset = 0; offset < value.length();) {
                int end = Math.min(offset + 16384, value.length());
                if (Character.isHighSurrogate(value.charAt(end-1))) end--;
                String part = value.substring(offset,end);
                batch.add(TEXT,version,finding,seq,index,chunk++,part,hash(part));
                offset = end;
            }
        }
        if (node.isObject()) node.fields().forEachRemaining(e ->
                property(seq,index,e.getKey(),childSection(section,e.getKey()),e.getValue()));
        if (node.isArray()) node.forEach(child -> property(seq,index,null,section,child));
    }

    private static String childSection(String parent,String name) {
        String nested=section(name);
        if (!"EXTENSIONS".equals(nested)) return nested;
        return switch (parent) {
            case "PROVENANCE","CONTEXT","REASONS" -> parent;
            default -> nested;
        };
    }

    public static String section(String name) {
        return switch (name) {
            case "occurrences" -> "OCCURRENCES";
            case "steps" -> "STEPS";
            case "edges" -> "EDGES";
            case "breaks" -> "BREAKS";
            case "primaryPath","impactStepIds","candidateStepIds" -> "PATHS";
            case "provenance","knowledgeSources","knowledge" -> "PROVENANCE";
            case "reasonCodes" -> "REASONS";
            case "context","lines","highlights" -> "CONTEXT";
            case "fact" -> "FACT";
            case "conclusion" -> "CONCLUSION";
            case "evidenceChain" -> "CHAIN";
            default -> "EXTENSIONS";
        };
    }

    public static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    public static String hash(String text) {
        return HexFormat.of().formatHex(digest().digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    public void index(long ordinal, KbFindingInput input, long count, String hash) {
        var meta = input.evidence();
        batch.add(INDEX,version,finding,ordinal,input.ruleId(),input.category(),input.severity(),input.title(),
                input.description(),input.filePath(),input.lineStart(),input.lineEnd(),input.symbol(),input.suggestion(),
                input.fingerprint(),meta.get("primaryOccurrenceId"),meta.get("matchedText"),count,meta.get("factKind"),
                meta.get("confidence"),meta.get("findingType"),meta.get("actionable"),meta.get("blocking"),
                meta.get("archReachability"),meta.get("conclusionStatus"),KbCandidatePolicy.VERSION,
                KbCandidatePolicy.classify(input.severity(),meta).name(),KbCandidatePolicy.uncertain(input.severity(),meta),hash);
    }
}
