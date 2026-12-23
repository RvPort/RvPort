package cn.rvport.backend.kb.runtime;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.core.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;

/** One sequential scanner per attempt. Only bounded, validated values reach the task. */
final class KbProgress {
    static final String PREFIX = "RVPORT_KB_PROGRESS ";
    static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).build();
    private static final Set<String> NUMBERS = Set.of("seq","elapsedMs","stageElapsedMs","processed","total","rssBytes");
    private static final Set<String> TEXT = Set.of("attemptId","schemaVersion","kind","stage","substage","unit");
    private static final Map<String,String> UNITS = Map.of("files","个文件单元","records","条记录","entities","次实体写入",
            "relations","次关系写入","queries","次查询","findings","条发现","bytes","字节");
    enum Phase {
        workspace(15,16,"检查工作区","Workspace"), knowledge(16,17,"加载知识库","Knowledge"),
        frontend(17,25,"解析源码","Source parsing"), normalizer(25,35,"归一化证据","Normalization"),
        analyzer(35,36,"分析证据","Analysis"), evidence_graph(35,36,"构建证据图","Evidence graph"),
        entity_index(35,40,"建立实体索引","Entity indexing"), relations(40,45,"构建证据关系","Relations"),
        proof_paths(45,50,"解析证明路径","Proof paths"), build_selection(50,52,"构建选择分析","Build selection"),
        test_assets(52,53,"识别测试资产","Test assets"), test_content(53,54,"分析测试内容","Test content"),
        test_selection(54,55,"测试选择分析","Test selection"), architecture_family(55,56,"分析架构家族","Architecture family"),
        function_multiversion(56,58,"分析函数多版本","Function versions"), candidate_usage(58,60,"分析候选用途","Candidate usage"),
        detector(60,62,"检测问题","Detection"), classifier(62,64,"分类问题","Classification"),
        assessor(64,65,"评估风险","Assessment"), projector(65,72,"生成报告","Report projection"),
        output(72,75,"写入制品","Output");
        final int start, next;
        final String zh, en;
        Phase(int start, int next, String zh, String en) {
            this.start=start; this.next=next; this.zh=zh; this.en=en;
        }
        static Phase parse(JsonNode n) {
            Phase stage=valueOf(n.path("stage").asText());
            Phase part=valueOf(n.path("substage").asText(stage.name()));
            boolean child=part.ordinal()>analyzer.ordinal() && part.ordinal()<detector.ordinal();
            if (child != n.has("substage") || (child && stage!=analyzer)) throw new IllegalArgumentException();
            return part;
        }
    }

    record Event(Phase phase, String kind, String unit, long count, long total, long rss, long elapsed, long since) {
        int percent() {
            return total<=0 ? phase.start : Math.min(phase.next-1,
                    phase.start+(int)((double)count / total * (phase.next-phase.start)));
        }
        String describe(boolean english) {
            String action = switch (kind) {
                case "finish" -> english ? "Finished " : "完成 · ";
                case "start" -> english ? "Started " : "开始 · ";
                default -> english ? "Running " : "进行中 · ";
            };
            return action+(english?phase.en:phase.zh)+metrics(english)+" · "+since/1000+(english?"s":" 秒");
        }
        String metrics(boolean english) {
            String counts = unit==null ? "" : " · "+count+(total<0?"":"/"+total)+" "+(english?unit:UNITS.get(unit));
            return counts+(rss<0?"":" · RSS "+rss/1048576+" MiB");
        }
    }

    private final String attempt;
    // Even a hostile producer can supply at most one start and finish per phase.
    final ArrayBlockingQueue<Event> queue = new ArrayBlockingQueue<>(Phase.values().length*3);
    private long seq;
    private long discarded;
    volatile Event last;
    private Event pending;
    long discarded() { return discarded; }
    KbProgress(UUID attempt) { this.attempt=attempt.toString(); }

    void accept(byte[] line) {
        discarded++;
        if (line.length>=2048) return;
        try {
            String text=StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(line)).toString();
            JsonNode n=JSON.readTree(text.substring(PREFIX.length()));
            if (!attempt.equals(n.path("attemptId").textValue()) || !"kb-progress-v1".equals(n.path("schemaVersion").textValue())) return;
            var fields=n.fields();
            while (fields.hasNext()) {
                var f=fields.next();
                var v=f.getValue();
                if (NUMBERS.contains(f.getKey())) {
                    if (!v.isIntegralNumber() || !v.canConvertToLong() || v.longValue()<0) return;
                } else if (!TEXT.contains(f.getKey()) || !v.isTextual()) return;
            }
            long id=n.path("seq").asLong(), elapsed=n.path("elapsedMs").asLong(-1), since=n.path("stageElapsedMs").asLong(-1);
            long count=n.path("processed").asLong(-1), total=n.path("total").asLong(-1);
            String kind=n.path("kind").asText(), unit=n.path("unit").textValue();
            if (id<=seq || since<0 || elapsed<since || !Set.of("start","pulse","finish").contains(kind)) return;
            if (unit==null ? count>=0 || total>=0 : !UNITS.containsKey(unit) || count<0 || total>=0 && count>total) return;
            Phase phase=Phase.parse(n);
            if (last!=null) {
                if (elapsed<last.elapsed || phase.ordinal()<last.phase.ordinal()) return;
                if (phase==last.phase && ("start".equals(kind) || "finish".equals(last.kind) || since<last.since
                        || count>=0 && count<last.count || last.unit!=null && unit!=null && !unit.equals(last.unit))) return;
            }
            discarded--;
            seq=id;
            Event value=new Event(phase,kind,unit,count,total,n.path("rssBytes").asLong(-1),elapsed,since);
            if (pending!=null) queue.remove(pending);
            pending="pulse".equals(kind)?value:null;
            last=value;
            queue.offer(value);
        } catch (IOException | IllegalArgumentException ignored) {
            // Untrusted progress is optional. Never copy it to the failure channel.
        }
    }
}
