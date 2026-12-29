package cn.rvport.backend.kb;

import com.fasterxml.jackson.core.JsonGenerator;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** 在隔离执行器输入目录内按选集写 V2。只缓存本次写入已验证的有限窗口。 */
public final class KbSkillWriter {
    private final JsonGenerator output;
    private final Path source;
    private final KbEvidenceReader reader;
    private final UUID version;
    private final java.util.function.Predicate<String> unavailable;
    private final LinkedHashMap<String,String> digests=new LinkedHashMap<>();
    private final LinkedHashMap<KbPinnedSource,Map<String,Object>> windows=new LinkedHashMap<>();

    public KbSkillWriter(JsonGenerator output,Path source,KbEvidenceReader reader,UUID version) {
        this(output,source,reader,version,path->false);
    }

    public KbSkillWriter(JsonGenerator output,Path source,KbEvidenceReader reader,UUID version,
                         java.util.function.Predicate<String> unavailable) {
        this.unavailable=unavailable;
        this.output=output;
        this.source=source;
        this.reader=reader;
        this.version=version;
    }

    public void write(Object value) throws IOException {
        if (value instanceof Map<?,?> object) {
            output.writeStartObject();
            for (var entry:object.entrySet()) {
                String name=entry.getKey().toString();
                output.writeFieldName(name);
                if (name.equals("context") && object.get("file") instanceof String path
                        && object.get("span") instanceof Map<?,?> span) {
                    output.writeObject(context(path,span,(Map<?,?>)entry.getValue()));
                } else write(entry.getValue());
            }
            output.writeEndObject();
        } else if (value instanceof Iterable<?> values) {
            output.writeStartArray();
            for (Object item:values) write(item);
            output.writeEndArray();
        } else output.writeObject(value);
    }

    private Map<String,Object> context(String path,Map<?,?> span,Map<?,?> state) {
        if (unavailable.test(path)) return Map.of("status","unavailable","reasonCodes",List.of("context_unavailable"),
                "lines",List.of(),"highlights",List.of(),"budget",Map.of("beforeLines",20,"afterLines",20,
                "maxLines",256,"maxCharacters",65536,"truncated",false));
        if (digests.size()>=4096) digests.clear();
        String hash=digests.computeIfAbsent(path,k->reader.fileDigest(version,k));
        var start=(Map<?,?>)span.get("start");
        var end=(Map<?,?>)span.get("end");
        var key=new KbPinnedSource(path,(int)start.get("line"),(int)start.get("column"),
                (int)end.get("line"),(int)end.get("column"),hash);
        Map<String,Object> result=windows.get(key);
        if (result==null) {
            var view=key.read(source,null,null,null);
            List<Object> lines=new ArrayList<>(), highlights=new ArrayList<>();
            for (var line:view.lines()) {
                String text=line.text();
                lines.add(Map.of("line",line.lineNumber(),"text",text));
                if (!line.highlighted()) continue;
                int left=line.lineNumber()==key.start()?KbPinnedSource.editorColumn(text,key.left()):1;
                int right=line.lineNumber()==key.end()?KbPinnedSource.editorColumn(text,key.right()):text.length()+1;
                if (right>left) highlights.add(Map.of("line",line.lineNumber(),
                        "startColumn",text.codePointCount(0,left-1)+1,"endColumn",text.codePointCount(0,right-1)+1));
            }
            result=Map.of("lines",lines,"highlights",highlights,"budget",Map.of("beforeLines",20,"afterLines",20,
                    "maxLines",256,"maxCharacters",65536,"truncated",view.truncated()));
            if (windows.size()>=128) windows.remove(windows.keySet().iterator().next());
            windows.put(key,result);
        }
        var merged=new LinkedHashMap<>(result);
        if ("unavailable".equals(state.get("status"))) {
            merged.put("lines",List.of());
            merged.put("highlights",List.of());
        } else if ("complete".equals(state.get("status")) && ((List<?>)result.get("highlights")).isEmpty()) {
            throw KbPinnedSource.unavailable();
        }
        merged.put("status",state.get("status"));
        merged.put("reasonCodes",state.get("reasonCodes"));
        return merged;
    }
}
