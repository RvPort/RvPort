package cn.rvport.backend.report.review;

import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.util.*;

/** 只投影一次。偏移以实际 UTF-8 字节计，暂存文件不挂入执行器。 */
final class ReviewBatchPlan {
    record Batch(List<ReviewItemSnapshot> items, long start, long end, byte[] prefix) {
        long bytes() { return prefix.length + end - start + 2; }

        String materialize(Path spool, Path target) throws IOException {
            var digest = digest();
            try (var file = FileChannel.open(spool);
                 var stream = new DigestOutputStream(Files.newOutputStream(target),digest)) {
                stream.write(prefix);
                var channel = Channels.newChannel(stream);
                for (long pos=start; pos<end;) {
                    long n=file.transferTo(pos,end-pos,channel);
                    if (n==0) throw new IOException("REPORT_AI_INDEX_INVALID");
                    pos+=n;
                }
                stream.write(']');
                stream.write('}');
            }
            return HexFormat.of().formatHex(digest.digest());
        }

        private static java.security.MessageDigest digest() {
            try { return java.security.MessageDigest.getInstance("SHA-256"); }
            catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        }
    }

    private record Counts(int blocking, int hints, int inactive) {
        Counts add(Map<?,?> finding) {
            Map<?,?> conclusion = finding.get("conclusion") instanceof Map<?,?> c ? c : Map.of();
            return new Counts(blocking+(Boolean.TRUE.equals(conclusion.get("blocking"))?1:0),
                    hints+(String.valueOf(conclusion.get("findingType")).toLowerCase(Locale.ROOT).contains("hint")?1:0),
                    inactive+(Set.of("inactive","not_selected").contains(String.valueOf(conclusion.get("archReachability")))?1:0));
        }
    }

    private final List<Batch> batches = new ArrayList<>();
    private final ObjectMapper mapper;
    private final JsonNode base;
    private final ReportAiBudget budget;
    private final long targetBytes;
    private final TaskExecutionContext context;
    private final Set<String> ids = new HashSet<>();
    private Counts counts;
    private Batch current;

    ReviewBatchPlan(ObjectMapper mapper, JsonNode base, ReportAiBudget budget, TaskExecutionContext context) {
        this.mapper=mapper;
        this.base=base;
        this.budget=budget;
        // V2 输出需完整保留输入。0 仅取消按输入字节提前拆批，仍预留完整回写的空间。
        this.targetBytes=budget.maxBatchInputBytes()==0 ? budget.maxBatchOutputBytes()
                : Math.min(budget.maxBatchInputBytes(),budget.maxBatchOutputBytes());
        this.context=context;
    }

    void append(ReviewItemSnapshot item, Map<?,?> finding, long start, long end) throws IOException {
        context.throwIfCancellationRequested();
        if (!ids.add(ExecutorEnhancementProjector.findingId(item)))
            throw ReportAiFailure.invalid("REPORT_AI_REVIEW_INPUT_INVALID");
        if (ids.size()>budget.maxTotalItems())
            throw limit("COUNT",ids.size(),budget.maxTotalItems(),"items");
        if (end>budget.maxWorkspaceBytes())
            throw limit("WORKSPACE",end,budget.maxWorkspaceBytes(),"bytes");
        if (current!=null) {
            var next=counts.add(finding);
            var prefix=prefix(next,current.items.size()+1);
            long combinedBytes=prefix.length+end-current.start+2;
            if (!budget.batchingEnabled() && combinedBytes>budget.maxBatchOutputBytes())
                throw limit("BATCH_INPUT",combinedBytes,budget.maxBatchOutputBytes(),"bytes");
            if (!budget.batchingEnabled() || (current.items.size()<budget.maxBatchItems() && combinedBytes<=targetBytes)) {
                current.items.add(item);
                current=new Batch(current.items,current.start,end,prefix);
                counts=next;
                return;
            }
            batches.add(current);
        }
        counts=new Counts(0,0,0).add(finding);
        current=new Batch(new ArrayList<>(List.of(item)),start,end,prefix(counts,1));
        // 不能拆散同一条证据链。超过建议大小的单条独立执行，但完整回写必须能装入输出预算。
        if (current.bytes()>budget.maxBatchOutputBytes())
            throw limit("BATCH_INPUT",current.bytes(),budget.maxBatchOutputBytes(),"bytes");
    }

    List<Batch> finish() {
        batches.add(current);
        return List.copyOf(batches);
    }

    Set<String> ids() { return ids; }

    private ReportAiFailure limit(String kind,long actual,long limit,String unit) {
        return new ReportAiFailure("REPORT_AI_REVIEW_INPUT_TOO_LARGE","PLAN",kind,actual,limit,unit,false);
    }

    private byte[] prefix(Counts counts,int n) throws IOException {
        var header=ExecutorEnhancementProjector.header(base,mapper,n);
        header.withObject("/summary").put("blocking",counts.blocking).put("hints",counts.hints)
                .put("issues",n-counts.hints).put("inactiveOrGuarded",counts.inactive);
        var bytes=new ByteArrayOutputStream();
        try (var json=mapper.getFactory().createGenerator(bytes)) {
            json.disable(JsonGenerator.Feature.AUTO_CLOSE_JSON_CONTENT);
            json.writeStartObject();
            for (var field:header.properties()) json.writeObjectField(field.getKey(),field.getValue());
            json.writeArrayFieldStart("findings");
        }
        return bytes.toByteArray();
    }
}
