package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.*;

/** 完整分母与稳定条目批次。大证据只影响磁盘配额，不再被当作单次模型输入拒绝。 */
public record ReportAiBatchPlan(String digest,List<List<ReviewItemSnapshot>> batches,int totalItems) {
    public static ReportAiBatchPlan create(ReportReviewManifest manifest,ObjectMapper mapper) throws IOException {
        return create(manifest,mapper,ReportAiBudget.defaults());
    }
    public static ReportAiBatchPlan create(ReportReviewManifest manifest,ObjectMapper mapper,ReportAiBudget budget) throws IOException {
        var expected=manifest.items().stream().filter(item->"SCANNER".equals(item.origin()) && item.decision().state()!=ReviewState.EXCLUDED)
                .sorted(Comparator.comparing(item->item.id().toString())).toList();
        if(expected.size()>budget.maxTotalItems())throw new ReportAiFailure("REPORT_AI_REVIEW_INPUT_TOO_LARGE","PLAN","COUNT",
                expected.size(),budget.maxTotalItems(),"items",false);
        var ids=new HashSet<UUID>();var batches=new ArrayList<List<ReviewItemSnapshot>>();
        for(var item:expected)if(!ids.add(item.id()))throw ReportAiFailure.invalid("REPORT_AI_REVIEW_INPUT_INVALID");
        for(int start=0;start<expected.size();start+=budget.maxBatchItems())
            batches.add(List.copyOf(expected.subList(start,Math.min(expected.size(),start+budget.maxBatchItems()))));
        var canonical=mapper.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        var ordered=new ReportReviewManifest(manifest.projectId(),manifest.sourceRevisionId(),manifest.contextHash(),manifest.mode(),
                manifest.selection(),manifest.source(),manifest.items().stream().sorted(Comparator.comparing(item->item.id().toString())).toList(),
                manifest.baseReportId(),manifest.baseReviewRevision(),manifest.sourceMetadata(),manifest.displayEvidence(),
                manifest.baseMigrationProjectionVersion(),manifest.policyVersion());
        return new ReportAiBatchPlan(hash(canonical,Map.of("protocol",ReportAiBudget.PROTOCOL,"reader",ReportAiBudget.READER,
                "readerDigest",readerDigest(),"evidenceFormat","fixed-kb-v2","budget",budget,"manifest",ordered,
                "ids",expected.stream().map(ReviewItemSnapshot::id).toList())),List.copyOf(batches),expected.size());
    }
    private static String readerDigest() throws IOException {
        try(var input=ReportEvidenceReader.class.getResourceAsStream("ReportEvidenceReader.class")) {
            if(input==null)throw ReportAiFailure.invalid("REPORT_AI_READER_UNAVAILABLE");return SourceSelection.hash(input.readAllBytes());
        }
    }
    static String hash(ObjectMapper mapper,Object value) throws IOException {
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            // Map.of 的遍历顺序在不同 JVM 间可能不同；配置检查点也必须采用规范顺序。
            try(var output=new DigestOutputStream(OutputStream.nullOutputStream(),digest)) {
                mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValue(output,value);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch(java.security.NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }
}
