package cn.rvport.backend.ai.enhancement;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;

/** 独立增强只数条目；报告只留下翻译所需的结论，跳过证据正文。 */
public record EnhancementStream(int total,int reviewed,ObjectNode projection) {
    private static final String REVIEW="org.rvport.kb-scanner.enhance-review";

    public static EnhancementStream read(Path file,ObjectMapper mapper,boolean project) throws IOException {
        int count=0, reviews=0;
        var root=mapper.createObjectNode();
        var rows=root.putArray("findings");
        boolean version=false;
        try (var p=mapper.getFactory().createParser(file.toFile())) {
            p.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            check(p.nextToken()==JsonToken.START_OBJECT);
            while (p.nextToken()!=JsonToken.END_OBJECT) {
                String key=p.currentName();
                var token=p.nextToken();
                if ("schemaVersion".equals(key)) version="2.0".equals(p.getText());
                else if ("findings".equals(key)) {
                    check(token==JsonToken.START_ARRAY);
                    while (p.nextToken()!=JsonToken.END_ARRAY) {
                        check(p.currentToken()==JsonToken.START_OBJECT);
                        var item=mapper.createObjectNode();
                        while (p.nextToken()!=JsonToken.END_OBJECT) {
                            String field=p.currentName();
                            var type=p.nextToken();
                            if ("id".equals(field) && type==JsonToken.VALUE_STRING) item.put(field,text(p));
                            else if ("extensions".equals(field) && type==JsonToken.START_OBJECT) {
                                if (extensions(p,item)) reviews++;
                            } else p.skipChildren();
                        }
                        count++;
                        if (project) rows.add(item);
                    }
                } else p.skipChildren();
            }
            check(version && p.nextToken()==null);
            return new EnhancementStream(count,reviews,root);
        } catch (IOException failure) {
            throw new IOException("AI_ENHANCE_SCAN_OUTPUT_INVALID",failure);
        }
    }

    private static boolean extensions(JsonParser p,ObjectNode item) throws IOException {
        boolean found=false;
        while (p.nextToken()!=JsonToken.END_OBJECT) {
            String name=p.currentName();
            var token=p.nextToken();
            if (!name.equals(REVIEW)) { p.skipChildren(); continue; }
            check(token==JsonToken.START_OBJECT);
            found=true;
            var view=item.putObject("extensions").putObject(REVIEW);
            while (p.nextToken()!=JsonToken.END_OBJECT) {
                String key=p.currentName();
                if (p.nextToken()==JsonToken.VALUE_STRING &&
                        java.util.Set.of("verdict","note","reason_category").contains(key)) view.put(key,text(p));
                else if ("evidence".equals(key) && p.currentToken()==JsonToken.START_ARRAY) {
                    var citations=view.putArray("evidence");
                    while (p.nextToken()!=JsonToken.END_ARRAY) {
                        if (p.currentToken()!=JsonToken.START_OBJECT || citations.size()>=8) {
                            p.skipChildren();
                            continue;
                        }
                        var citation=citations.addObject();
                        while (p.nextToken()!=JsonToken.END_OBJECT) {
                            var field=p.currentName();
                            if (p.nextToken()==JsonToken.VALUE_STRING && java.util.Set.of("quote","lines","source").contains(field)
                                    && p.getTextLength()<=1024) citation.put(field,p.getText());
                            else p.skipChildren();
                        }
                    }
                } else p.skipChildren();
            }
        }
        return found;
    }

    private static String text(JsonParser p) throws IOException {
        check(p.getTextLength()<=65536);
        return p.getText();
    }

    private static void check(boolean valid) throws IOException {
        if (!valid) throw new IOException("AI_ENHANCE_SCAN_OUTPUT_INVALID");
    }
}
