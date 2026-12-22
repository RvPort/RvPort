package cn.rvport.backend.kb.runtime;

import cn.rvport.backend.kb.*;
import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.util.*;
import java.util.function.*;

/** 一次解析同时生成脱敏制品与关系行。数组始终按扫描器原序处理。 */
public final class KbResultStream {
    public record Result(KbScannerResult header, int findings, long occurrences, int diagnostics, int batches) {}
    public record Item(UUID id, int ordinal, KbFindingInput input, int count, String hash) {}
    public static class Limit extends IOException {
        final long actual;
        final long maximum;
        final String dimension;
        Limit(long actual, long maximum, String dimension) {
            super("KB_SCAN_RESULT_TOO_LARGE");
            this.actual=actual;
            this.maximum=maximum;
            this.dimension=dimension;
        }
    }
    private final ObjectMapper mapper;
    private final BiFunction<String,String,String> sanitize;
    private final KbWriteBatch batch;
    private final UUID version;
    private int findings;
    private long occurrences;
    private int diagnostics;
    private JsonGenerator output;
    private KbV3Import v3;

    public KbResultStream expected(String versionName, Path sourceRoot) {
        if ("3.0".equals(versionName)) v3 = new KbV3Import(version,batch,sourceRoot,sanitize);
        else if ("2.0".equals(versionName)) v3=null;
        else throw new IllegalArgumentException("KB_SCAN_SCHEMA_VERSION_INVALID");
        return this;
    }
    String manifest() { return v3.manifest; }
    String rawDigest() { return v3.rawDigest; }

    public KbResultStream(ObjectMapper mapper, BiFunction<String,String,String> sanitize, KbWriteBatch batch, UUID version) {
        this.mapper=mapper;
        this.sanitize=sanitize;
        this.batch=batch;
        this.version=version;
    }

    public Result read(Path source, long limit, Function<KbScannerResult.Finding,KbFindingInput> mapping,
                       Consumer<Item> index) throws IOException {
        if (limit < 0) throw new IllegalArgumentException("Negative KB result byte limit");
        if (limit > 0) {
            long size = Files.size(source);
            if (size > limit) throw new Limit(size,limit,"FILE_BYTES");
        }
        var actual=KbEvidenceRows.digest();
        Path staged = Files.createTempFile(source.getParent(),"sanitized-", ".json");
        ObjectNode header = mapper.createObjectNode();
        try (KbV3Import dictionary=v3) {
            if (dictionary!=null) dictionary.prepare(source,limit,mapper);
            try (var stream = new java.security.DigestInputStream(bounded(Files.newInputStream(source),limit),actual);
                 var parser = mapper.getFactory().createParser(stream);
                 var writer = mapper.getFactory().createGenerator(Files.newOutputStream(staged))) {
                parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
                output=writer;
                require(parser.nextToken()==JsonToken.START_OBJECT);
                writer.writeStartObject();
                boolean array = false;
                while (parser.nextToken()!=JsonToken.END_OBJECT) {
                    String field=parser.currentName();
                    writer.writeFieldName(field);
                    var token=parser.nextToken();
                    if (v3!=null && KbV3Import.TABLES.contains(field)) {
                        writer.writeStartArray();
                        while (parser.nextToken()!=JsonToken.END_ARRAY) {
                            ObjectNode row=(ObjectNode)unit(parser,field);
                            if (!"files".equals(field)) {
                                String ref=row.path("ref").asText();
                                if (!ref.equals(v3.mapped(ref))) continue;
                                v3.emitBefore(field,ref,writer);
                            }
                            writer.writeTree(row);
                        }
                        if (!"files".equals(field)) v3.emitBefore(field,null,writer);
                        writer.writeEndArray();
                    } else if (v3!=null && "extensions".equals(field)) {
                        extension(parser,field,0);
                    } else if ("findings".equals(field)) {
                        require(token==JsonToken.START_ARRAY);
                        array=true;
                        writer.writeStartArray();
                        while (parser.nextToken()!=JsonToken.END_ARRAY) {
                            Item item = finding(parser,UUID.randomUUID(),mapping);
                            index.accept(item);
                        }
                        writer.writeEndArray();
                    } else if ("diagnostics".equals(field)) {
                        require(token==JsonToken.START_ARRAY);
                        var preview=header.putArray(field);
                        writer.writeStartArray();
                        while (parser.nextToken()!=JsonToken.END_ARRAY) {
                            diagnostic(parser,preview);
                        }
                        writer.writeEndArray();
                    } else {
                        JsonNode value=unit(parser,field);
                        writer.writeTree(value);
                        if (Set.of("scan","schemaVersion","summary").contains(field)) header.set(field,value);
                    }
                }
                writer.writeEndObject();
                require(array && (v3==null?"2.0":"3.0").equals(header.path("schemaVersion").asText()) && parser.nextToken()==null);
                if (v3!=null) v3.verify(header,actual,findings);
            }
            var result=mapper.treeToValue(header,KbScannerResult.class);
            batch.flush();
            Files.move(staged, source, StandardCopyOption.REPLACE_EXISTING);
            return new Result(result,findings,occurrences,diagnostics,batch.batches());
        } finally { Files.deleteIfExists(staged); }
    }

    static InputStream bounded(InputStream input,long limit) {
        if (limit == 0) return input;
        return new FilterInputStream(input) {
            long read;
            private void count(int n) throws IOException {
                if (n>0 && (read+=n)>limit) throw new Limit(read,limit,"READ_BYTES");
            }
            public int read() throws IOException { int n = super.read(); count(n<0?0:1); return n; }
            public int read(byte[] b,int off,int len) throws IOException {
                int n=super.read(b,off,len);
                count(n);
                return n;
            }
        };
    }

    public Item finding(JsonParser parser, UUID id, Function<KbScannerResult.Finding,KbFindingInput> mapping) throws IOException {
        require(parser.currentToken()==JsonToken.START_OBJECT);
        var rows = new KbEvidenceRows(version,id,batch);
        var digest=KbEvidenceRows.digest();
        var root=mapper.createObjectNode();
        int count=0;
        try (var hash=mapper.getFactory().createGenerator(new DigestOutputStream(OutputStream.nullOutputStream(),digest))) {
            var out = output == null ? hash : output;
            out.writeStartObject();
            if (out!=hash) hash.writeStartObject();
            while (parser.nextToken()!=JsonToken.END_OBJECT) {
                String field=parser.currentName();
                out.writeFieldName(field);
                if (out!=hash) hash.writeFieldName(field);
                var token=parser.nextToken();
                if (token==JsonToken.START_ARRAY) {
                    int size=array(parser,rows,"FINDING",field,root.putArray(field),hash);
                    if ("occurrences".equals(field)) count=size;
                } else if (token==JsonToken.START_OBJECT && Set.of("fact","conclusion","evidenceChain").contains(field)) {
                    var part=root.putObject(field);
                    out.writeStartObject();
                    if (out!=hash) hash.writeStartObject();
                    while (parser.nextToken()!=JsonToken.END_OBJECT) {
                        String name=parser.currentName();
                        out.writeFieldName(name);
                        if (out!=hash) hash.writeFieldName(name);
                        if (v3!=null && "evidenceChain".equals(field))
                            require(!"steps".equals(name) && !"edges".equals(name));
                        if (parser.nextToken()==JsonToken.START_ARRAY) {
                            String target=v3!=null && name.equals("stepRefs")?"steps":v3!=null && name.equals("edgeRefs")?"edges":name;
                            array(parser,rows,KbEvidenceRows.section(field),name,part.putArray(target),hash);
                        } else part.set(name,write(parser,name,hash));
                    }
                    out.writeEndObject();
                    if (out!=hash) hash.writeEndObject();
                    if (v3!=null && field.equals("evidenceChain")) {
                        require(part.path("steps").isArray() && part.path("edges").isArray()
                                && part.path("primaryPath").size()==1
                                && part.path("rootStepId").equals(part.path("primaryPath").get(0)));
                        part.putArray("primaryPath");
                    }
                    rows.entity(KbEvidenceRows.section(field),field,"FINDING",0,part);
                } else {
                    require(!field.equals("occurrences") || token==JsonToken.VALUE_NULL);
                    root.set(field,write(parser,field,hash));
                }
            }
            out.writeEndObject();
            if (out!=hash) hash.writeEndObject();
        }
        if (v3!=null) require(root.hasNonNull("id") && root.hasNonNull("evidenceChain") &&
                root.path("fact").path("primaryLocation").hasNonNull("file") && root.hasNonNull("conclusion") && count>0);
        var scalar=mapper.treeToValue(root,KbScannerResult.Finding.class);
        var input=mapping.apply(scalar);
        for (String key : List.of("fact","conclusion","evidenceChain")) {
            if (root.path(key).isObject()) root.remove(key);
        }
        if (root.hasNonNull("occurrences")) root.putArray("occurrences");
        rows.entity("ROOT",null,"FINDING",0,root);
        occurrences+=count;
        return new Item(id,findings++,input,count,HexFormat.of().formatHex(digest.digest()));
    }

    private int array(JsonParser parser,KbEvidenceRows rows,String owner,String field,ArrayNode preview,
                      JsonGenerator hash) throws IOException {
        hash.writeStartArray();
        if (output!=null) output.writeStartArray();
        int i=0;
        while (parser.nextToken()!=JsonToken.END_ARRAY) {
            if (v3!=null && (field.equals("stepRefs") || field.equals("edgeRefs"))) {
                boolean step=field.equals("stepRefs");
                require(owner.equals("CHAIN") && parser.currentToken()==JsonToken.VALUE_STRING);
                String original=parser.getText();
                require(original.length()==66 && original.startsWith(step?"s:":"e:"));
                String ref=v3.mapped(original);
                hash.writeString(ref);
                output.writeString(ref);
                rows.member(step?"STEPS":"EDGES",i++,ref);
                continue;
            }
            JsonNode row=write(parser,field,hash);
            if (v3!=null && "CHAIN".equals(owner)) {
                if ("primaryPath".equals(field) || "impactStepIds".equals(field)) {
                    rows.check(field,row,i);
                    if (i==0 && "primaryPath".equals(field)) preview.add(row);
                }
                if ("breaks".equals(field)) {
                    if (row.hasNonNull("fromStepId")) rows.check(field,row.get("fromStepId"),i);
                    for (JsonNode id:row.path("candidateStepIds")) rows.check(field,id,i);
                }
            }
            if ("occurrences".equals(field)) {
                require(row.isObject());
                if (v3!=null) require(row.hasNonNull("id") && row.path("location").hasNonNull("file"));
                if (preview.isEmpty() && row.hasNonNull("location")) preview.add(row);
            }
            rows.entity(KbEvidenceRows.section(field),field,owner,i++,row);
        }
        hash.writeEndArray();
        if (output!=null) output.writeEndArray();
        return i;
    }

    private JsonNode write(JsonParser parser,String name,JsonGenerator hash) throws IOException {
        JsonNode node=unit(parser,name);
        hash.writeTree(node);
        if (output!=null) output.writeTree(node);
        return node;
    }

    // 同一宏的聚合诊断可能引用几十万个证据。逐条净化后直写归档，
    // 预览只在原有 2 KiB 范围内组装，超限放弃预览，不裁剪归档。
    private void diagnostic(JsonParser p,ArrayNode preview) throws IOException {
        boolean keep=++diagnostics<=10;
        require(p.currentToken()==JsonToken.START_OBJECT);
        ObjectNode small=mapper.createObjectNode();
        int[] cost={64};
        output.writeStartObject();
        while (p.nextToken()!=JsonToken.END_OBJECT) {
            String key=p.currentName();
            output.writeFieldName(key);
            var token=p.nextToken();
            if (Set.of("refs","findingIds").contains(key)) {
                require(token==JsonToken.START_ARRAY);
                output.writeStartArray();
                ArrayNode values=small.putArray(key);
                while (p.nextToken()!=JsonToken.END_ARRAY) {
                    JsonNode ref=node(p,key,new int[]{0},2);
                    output.writeTree(ref);
                    if (keep) {
                        values.add(ref);
                        keep=small.toString().length()<=2048;
                    }
                }
                output.writeEndArray();
            } else {
                JsonNode value=node(p,key,cost,1);
                output.writeTree(value);
                if (keep) {
                    small.set(key,value);
                    keep=small.toString().length()<=2048;
                }
            }
        }
        output.writeEndObject();
        if (keep && small.toString().length()<=2048) preview.add(small);
    }

    private void extension(JsonParser p,String field,int depth) throws IOException {
        if (depth>100) throw new Limit(depth,100,"DEPTH");
        if (p.currentToken()==JsonToken.START_ARRAY) {
            output.writeStartArray();
            while (p.nextToken()!=JsonToken.END_ARRAY) extension(p,field,depth+1);
            output.writeEndArray();
        } else if (p.currentToken()==JsonToken.START_OBJECT) {
            output.writeStartObject();
            while (p.nextToken()!=JsonToken.END_OBJECT) {
                String key=p.currentName();
                output.writeFieldName(key);
                p.nextToken();
                extension(p,key,depth+1);
            }
            output.writeEndObject();
        } else output.writeTree(unit(p,field));
    }

    JsonNode unit(JsonParser parser,String field) throws IOException {
        return node(parser,field,new int[]{0},0);
    }

    private JsonNode node(JsonParser p,String field,int[] cost,int depth) throws IOException {
        if (depth>100) throw new Limit(depth,100,"DEPTH");
        cost[0]+=64;
        if (cost[0]>4194304) throw new Limit(cost[0],4194304,"MEMBER_BYTES");
        switch(p.currentToken()) {
            case START_OBJECT -> {
                ObjectNode object=mapper.createObjectNode();
                while(p.nextToken()!=JsonToken.END_OBJECT) {
                    String key=p.currentName();
                    p.nextToken();
                    object.set(key,node(p,key,cost,depth+1));
                }
                if (v3!=null) KbV3Import.location(object);
                return object;
            }
            case START_ARRAY -> {
                ArrayNode array=mapper.createArrayNode();
                while(p.nextToken()!=JsonToken.END_ARRAY) array.add(node(p,field,cost,depth+1));
                return array;
            }
            case VALUE_STRING -> {
                String value=sanitize.apply(field,p.getText());
                cost[0]+=value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                if (cost[0]>4194304) throw new Limit(cost[0],4194304,"MEMBER_BYTES");
                return TextNode.valueOf(value);
            }
            default -> { return mapper.readTree(p); }
        }
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("KB_SCAN_RESULT_INVALID");
    }
}
