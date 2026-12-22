package cn.rvport.backend.kb.runtime;

import cn.rvport.backend.common.path.ServerPathGuard;
import cn.rvport.backend.kb.*;
import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.BiFunction;

/** 第一遍只读取清单和定义，第二遍再处理成员；输入在两次消费时必须完全一致。 */
final class KbV3Import implements AutoCloseable {
    // 只暂存脱敏后改变排序的定义。磁盘中只写净化后的值，索引受改写数量上限约束。
    private final NavigableMap<String,Long> offsets = new TreeMap<>();
    private RandomAccessFile rewritten;
    private Path spool;

    private void remember(Path source, String ref, JsonNode value, ObjectMapper mapper) throws IOException {
        if (rewritten==null) {
            spool=Files.createTempFile(source.getParent(),"sanitized-definitions-", ".tmp");
            rewritten=new RandomAccessFile(spool.toFile(),"rw");
        }
        check(offsets.putIfAbsent(ref,rewritten.getFilePointer())==null);
        byte[] bytes=mapper.writeValueAsBytes(value);
        rewritten.writeInt(bytes.length);
        rewritten.write(bytes);
    }

    void emitBefore(String table, String next, JsonGenerator writer) throws IOException {
        String ref;
        while ((ref=offsets.ceilingKey(table.substring(0,1)))!=null && ref.charAt(0)==table.charAt(0)) {
            if (next!=null && ref.compareTo(next)>=0) {
                check(!ref.equals(next));
                return;
            }
            rewritten.seek(offsets.remove(ref));
            byte[] bytes=new byte[rewritten.readInt()];
            rewritten.readFully(bytes);
            writer.writeStartObject();
            writer.writeStringField("ref",ref);
            writer.writeFieldName("value");
            writer.writeRawValue(new String(bytes,StandardCharsets.UTF_8));
            writer.writeEndObject();
        }
    }

    @Override public void close() throws IOException {
        if (spool!=null) {
            try { if(rewritten!=null) rewritten.close(); }
            finally { Files.deleteIfExists(spool); }
        }
    }
    static final Set<String> TABLES = Set.of("files","steps","edges");
    private static final Set<String> REQUIRED = Set.of("schemaVersion","files","steps","edges",
            "summary","project","scan","findings","diagnostics");
    private final UUID version;
    private final KbEvidenceRows definitions;
    private final KbWriteBatch batch;
    private final Path root;
    private final BiFunction<String,String,String> sanitize;
    private final Map<String,String> changes = new HashMap<>();
    private final MessageDigest digest = KbEvidenceRows.digest();
    String manifest;
    String rawDigest;

    KbV3Import(UUID version, KbWriteBatch batch, Path root, BiFunction<String,String,String> sanitize) {
        this.version=version;
        this.batch=batch;
        this.root=root;
        this.sanitize=sanitize;
        definitions=new KbEvidenceRows(version,version,batch);
    }

    void prepare(Path source, long limit, ObjectMapper mapper) throws IOException {
        var input=KbEvidenceRows.digest();
        var raw=new KbResultStream(mapper,(k,v)->v,batch,version);
        Set<String> missing=new HashSet<>(REQUIRED);
        try (var stream=new DigestInputStream(KbResultStream.bounded(Files.newInputStream(source),limit),input);
             var p=mapper.getFactory().createParser(stream)) {
            p.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            check(p.nextToken()==JsonToken.START_OBJECT);
            while(p.nextToken()!=JsonToken.END_OBJECT) {
                String key=p.currentName();
                check(missing.remove(key) || "extensions".equals(key));
                var token=p.nextToken();
                if (TABLES.contains(key)) {
                    check(token==JsonToken.START_ARRAY);
                    byte[] previous=null;
                    while(p.nextToken()!=JsonToken.END_ARRAY) {
                        JsonNode entry=raw.unit(p,key);
                        String order=key.equals("files") ? file(entry) : define(key,entry);
                        if (changes.containsKey(order)) remember(source,mapped(order),entry.get("value"),mapper);
                        byte[] current=order.getBytes(StandardCharsets.UTF_8);
                        check(previous==null || Arrays.compareUnsigned(previous,current)<0);
                        previous=current;
                    }
                } else if ("schemaVersion".equals(key)) check("3.0".equals(p.getText()));
                else p.skipChildren();
            }
            check(missing.isEmpty() && p.nextToken()==null);
        }
        rawDigest=hex(input);
        manifest=hex(digest);
    }

    private String file(JsonNode entry) throws IOException {
        String file=required(entry,"file");
        var size=entry.path("bytes");
        check(entry.size()==3 && size.isIntegralNumber() && size.canConvertToLong() &&
                file.equals(sanitize.apply("file",file)) && !file.contains("\\") && !file.contains("\0")
                && !file.startsWith("/") && !file.matches("^[^/]*:.*") &&
                Arrays.stream(file.split("/",-1)).noneMatch(p -> p.isEmpty() || p.equals(".") || p.equals("..")));
        Path path;
        try {
            path=ServerPathGuard.resolveExistingRelativeFileUnderRoot(root,file);
        } catch (RuntimeException e) { throw new IOException("KB_SCAN_PATH_INVALID",e); }
        var sha=KbEvidenceRows.digest();
        try (var stream=new DigestInputStream(Files.newInputStream(path),sha)) {
            check(stream.transferTo(OutputStream.nullOutputStream())==size.longValue());
        }
        String hash=hex(sha);
        check(hash.equals(required(entry,"sha256")));
        digest.update((file+'\0'+hash+'\0'+size.longValue()+"\n").getBytes(StandardCharsets.UTF_8));
        batch.add(KbWriteBatch.Target.FILE,version,file,size.longValue(),hash);
        return file;
    }

    private String define(String table, JsonNode entry) throws IOException {
        String kind=table.equals("steps")?"step":"edge";
        String ref=required(entry,"ref");
        JsonNode value=entry.path("value");
        check(entry.size()==2 && value.isObject() && ref.equals(KbCanonical.ref(kind,value)));
        required(value,"id");
        required(value,"kind");
        if (kind.equals("edge")) {
            required(value,"fromStepId");
            required(value,"toStepId");
        }
        if (clean(value,kind)) {
            if (changes.size()>=16384) throw new KbResultStream.Limit(changes.size()+1,16384,"REDACTED_REFS");
            changes.put(ref,KbCanonical.ref(kind,value));
        }
        definitions.definition(table.toUpperCase(Locale.ROOT),mapped(ref),value);
        return ref;
    }

    private boolean clean(JsonNode node, String field) throws IOException {
        boolean changed=false;
        if (node instanceof ObjectNode obj) {
            for (var fields=obj.fields();fields.hasNext();) {
                var pair=fields.next();
                String key=pair.getKey();
                JsonNode v=pair.getValue();
                if (v.isTextual()) {
                    String replacement=sanitize.apply(key,v.textValue());
                    if (!replacement.equals(v.textValue())) {
                        check(!Set.of("file","id","fromStepId","toStepId").contains(key));
                        obj.put(key,replacement);
                        changed=true;
                    }
                } else changed |= clean(v,key);
            }
            location(obj);
        } else if (node instanceof ArrayNode arr) {
            for (int i=0;i<arr.size();i++) {
                JsonNode v=arr.get(i);
                if (!v.isTextual()) changed |= clean(v,field);
                else {
                    var replacement=sanitize.apply(field,v.textValue());
                    changed |= !replacement.equals(v.textValue());
                    arr.set(i,TextNode.valueOf(replacement));
                }
            }
        }
        return changed;
    }

    static void location(JsonNode obj) throws IOException {
        if (!obj.has("span") || !obj.has("file")) return;
        JsonNode state=obj.path("context");
        check(state.size()==2 && state.has("status") && state.path("reasonCodes").isArray());
        var start=obj.path("span").path("start");
        var end=obj.path("span").path("end");
        for (var point:List.of(start,end)) {
            for (String key:List.of("line","column")) check(point.path(key).isInt() && point.get(key).intValue()>0);
        }
        int order=Integer.compare(end.get("line").intValue(),start.get("line").intValue());
        check(order>0 || order==0 && end.get("column").intValue()>=start.get("column").intValue());
    }

    String mapped(String ref) { return changes.getOrDefault(ref,ref); }

    void verify(JsonNode header, MessageDigest actual, int count) throws IOException {
        check(offsets.isEmpty() && rawDigest.equals(hex(actual)) && manifest.equals(header.path("scan").path("sourceManifestSha256").textValue())
                && header.path("summary").path("findings").asInt(-1)==count);
    }

    static String hex(MessageDigest hash) { return HexFormat.of().formatHex(hash.digest()); }

    static String required(JsonNode node, String key) throws IOException {
        check(node.path(key).isTextual() && !node.get(key).asText().isBlank());
        return node.get(key).textValue();
    }

    static void check(boolean valid) throws IOException {
        if (!valid) throw new IOException("KB_SCAN_RESULT_INVALID");
    }
}
