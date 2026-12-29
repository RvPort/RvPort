package cn.rvport.backend.report.review;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.Files;
import java.util.*;

/** 强制核对投影集合。特殊文件的明确结论需要能回指固定扫描证据或原始字节。 */
final class ReportEvidenceCheck {
    private static final String REVIEW="org.rvport.kb-scanner.enhance-review";
    private static final Set<String> VERDICTS=Set.of("not_needed","needs_migration","uncertain","scope_out");

    private ReportEvidenceCheck() {}

    static Set<String> validate(List<ReviewItemSnapshot> items, JsonNode output, ObjectMapper mapper,
                                ReportSourcePreparation.Prepared prepared) throws IOException {
        Map<String,ReviewItemSnapshot> expected=new HashMap<>();
        for (var item:items) {
            String id=ExecutorEnhancementProjector.findingId(item);
            if (!id.isBlank() && expected.put(id,item)!=null) throw invalid();
        }
        Map<String,JsonNode> pending=new HashMap<>();
        Set<String> seen=new HashSet<>();
        for (var row:output.path("findings")) {
            String id=row.path("id").asText("");
            if (id.isBlank() || !seen.add(id)) throw invalid();
            var item=expected.remove(id);
            if (item==null) continue;
            var review=row.path("extensions").path(REVIEW);
            String verdict=review.path("verdict").asText();
            if (!VERDICTS.contains(verdict)) throw invalid();
            String path=item.relativePath();
            if (path!=null && prepared.special(path) && !rawCitation(prepared,item,review)) pending.put(id,review);
        }
        if (!expected.isEmpty()) throw invalid();
        // 只在有缺口时逐项重读本次的只读输入，绝不采信模型回写的 fact。
        if (!pending.isEmpty()) {
            var input=prepared.source().resolveSibling("input/scan-result.json");
            try (var parser=mapper.getFactory().createParser(input.toFile())) {
                parser.nextToken();
                while (parser.nextToken()==JsonToken.FIELD_NAME) {
                    String key=parser.currentName();
                    parser.nextToken();
                    if (!"findings".equals(key)) { parser.skipChildren(); continue; }
                    while (parser.nextToken()==JsonToken.START_OBJECT) {
                        JsonNode finding=mapper.readTree(parser);
                        String id=finding.path("id").asText();
                        JsonNode review=pending.get(id);
                        if (review!=null && independent(finding,review)) pending.remove(id);
                    }
                    break;
                }
            }
        }
        return pending.keySet();
    }

    private static boolean independent(JsonNode finding, JsonNode review) {
        for (var ev:review.path("evidence")) {
            String quote=ev.path("quote").asText("").strip();
            if (!valid(quote)) continue;
            for (String key:List.of("fact","occurrences","evidenceChain")) {
                if (!ev.path("source").asText("").startsWith(key)) continue;
                for (JsonNode line:finding.path(key).findValues("text"))
                    if (line.asText().contains(quote)) return true;
            }
        }
        return false;
    }

    private static boolean rawCitation(ReportSourcePreparation.Prepared prepared, ReviewItemSnapshot item,
                                       JsonNode review) throws IOException {
        if (!prepared.raw().contains(item.relativePath()) || item.startLine()==null || review.path("evidence").isEmpty())
            return false;
        byte[] bytes=Files.readAllBytes(prepared.source().resolve(item.relativePath()));
        var encodings=switch (SourceTextProbe.classify(bytes)) {
            case UTF16_LE -> List.of("UTF-16LE");
            case UTF16_BE -> List.of("UTF-16BE");
            default -> List.of("UTF-8","GB18030","windows-1252");
        };
        for (String encoding:encodings) {
            try {
                String text=Charset.forName(encoding).newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                int start=item.startLine();
                int end=Objects.requireNonNullElse(item.endLine(),start);
                String anchor=text.lines().skip(Math.max(0,start-1)).limit(Math.clamp((long)end-start+1,1,256))
                        .collect(java.util.stream.Collectors.joining("\n"));
                for (var ev:review.path("evidence")) {
                    String quote=ev.path("quote").asText("").strip();
                    if (valid(quote) && anchor.contains(quote)) return true;
                }
            } catch (CharacterCodingException invalid) {
                // 严格解码失败时继续尝试下一候选，不使用替换字符。
            }
        }
        return false;
    }

    private static boolean valid(String quote) {
        return quote.length()>=4 && quote.indexOf('\ufffd')<0;
    }

    private static ReportAiFailure invalid() {
        return ReportAiFailure.invalid("REPORT_AI_OUTPUT_INVALID");
    }
}
