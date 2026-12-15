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
        Path staged = Files.createTempFile(source.getParent(),"sanitized-", ".json");
        ObjectNode header = mapper.createObjectNode();
        try {
            try (var stream = bounded(Files.newInputStream(source),limit);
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
                    if ("findings".equals(field)) {
                        require(token==JsonToken.START_ARRAY);
                        array=true;
                        writer.writeStartArray();
                        while (parser.nextToken()!=JsonToken.END_ARRAY) {
                            Item item = finding(parser,UUID.randomUUID(),mapping);
                            index.accept(item);
                        }
                        writer.writeEndArray();
                    } else if ("diagnostics".equals(field) && token==JsonToken.START_ARRAY) {
                        var preview=header.putArray(field);
                        writer.writeStartArray();
                        while (parser.nextToken()!=JsonToken.END_ARRAY) {
                            JsonNode row=unit(parser,field);
                            writer.writeTree(row);
                            if (++diagnostics<=10 && row.toString().length()<=2048) preview.add(row);
                        }
                        writer.writeEndArray();
                    } else {
                        JsonNode value=unit(parser,field);
                        writer.writeTree(value);
                        if (Set.of("scan","schemaVersion","summary").contains(field)) header.set(field,value);
                    }
                }
                writer.writeEndObject();
                require(array && "2.0".equals(header.path("schemaVersion").asText()) && parser.nextToken()==null);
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
                        if (parser.nextToken()==JsonToken.START_ARRAY) {
                            array(parser,rows,KbEvidenceRows.section(field),name,part.putArray(name),hash);
                        } else part.set(name,write(parser,name,hash));
                    }
                    out.writeEndObject();
                    if (out!=hash) hash.writeEndObject();
                    rows.entity(KbEvidenceRows.section(field),field,"FINDING",0,part);
                } else {
                    require(!field.equals("occurrences") || token==JsonToken.VALUE_NULL);
                    root.set(field,write(parser,field,hash));
                }
            }
            out.writeEndObject();
            if (out!=hash) hash.writeEndObject();
        }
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
            JsonNode row=write(parser,field,hash);
            if ("occurrences".equals(field)) {
                require(row.isObject());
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

    private JsonNode unit(JsonParser parser,String field) throws IOException {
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
