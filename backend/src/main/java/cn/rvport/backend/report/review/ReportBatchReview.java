package cn.rvport.backend.report.review;

import cn.rvport.backend.ai.enhancement.EnhancementStream;
import cn.rvport.backend.task.TaskLogType;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** 顺序调用原执行器，只有当前分片和固定源码挂入容器。所有批次成功后才交给报告发布器。 */
final class ReportBatchReview {
    interface Execute { Path run() throws IOException, InterruptedException; }

    private final ObjectMapper mapper;
    private final ReportAiBudget budget;
    private final TaskExecutionContext context;
    private final ReportSourcePreparation.Prepared source;
    private final ReviewBatchCheckpoints checkpoints;

    ReportBatchReview(ObjectMapper mapper, ReportAiBudget budget, TaskExecutionContext context,
                      ReportSourcePreparation.Prepared source, ReviewBatchCheckpoints checkpoints) {
        this.mapper=mapper;
        this.budget=budget;
        this.context=context;
        this.source=source;
        this.checkpoints=checkpoints;
    }

    ReportAiReviewRuntime.Reviewed run(ReviewBatchPlan plan, Path spool, List<ReviewItemSnapshot> items,
                                        Execute execute) throws IOException, InterruptedException {
        var batches=plan.finish();
        var input=source.source().resolveSibling("input/scan-result.json");
        var output=source.source().resolveSibling("output");
        var results=new ArrayList<AiReviewValidator.Result>();
        var suggestions=new ArrayList<ReportEnhancementSuggestion>();
        var novel=new HashSet<String>();
        int limited=0, restored=0;
        int total=plan.ids().size();
        for (int i=0;i<batches.size();i++) {
            context.throwIfCancellationRequested();
            var batch=batches.get(i);
            String label=(i+1)+"/"+batches.size();
            String digest=batch.materialize(spool,input);
            String metrics=" batch="+label+" items="+batch.items().size()+" bytes="+batch.bytes();
            context.log(TaskLogType.STDOUT,"开始复核 / Starting review"+metrics);
            try {
                var verified=batches.size()>1 ? checkpoints.load(i,digest) : null;
                if (verified==null) {
                    ReportSourceMaterializer.remove(output);
                    var file=execute.run();
                    context.throwIfCancellationRequested();
                    long size=Files.size(file);
                    if (size>budget.maxBatchOutputBytes())
                        throw new ReportAiFailure("REPORT_AI_OUTPUT_LIMIT_EXCEEDED","VALIDATION","BATCH_OUTPUT",
                                size,budget.maxBatchOutputBytes(),"bytes",false);
                    verified=verify(batch,plan.ids(),EnhancementStream.read(file,mapper,true).projection());
                    verified.validate(batch);
                    if (batches.size()>1) checkpoints.save(i,digest,verified);
                } else {
                    verified.validate(batch);
                    restored++;
                    context.log(TaskLogType.STDOUT,"已恢复已校验批次 / Restored verified batch"+metrics);
                }
                results.addAll(verified.results());
                suggestions.addAll(verified.suggestions());
                novel.addAll(verified.novelIds());
                limited+=verified.limited();
            } catch (IOException ex) {
                String code=switch (String.valueOf(ex.getMessage())) {
                    case "AI_ENHANCE_SCAN_OUTPUT_MISSING" -> "REPORT_AI_OUTPUT_MISSING";
                    case "AI_ENHANCE_SCAN_OUTPUT_INVALID" -> "REPORT_AI_OUTPUT_INVALID";
                    default -> "REPORT_AI_EXECUTION_FAILED";
                };
                if (ex instanceof ReportAiFailure failure) code=failure.getMessage();
                context.log(TaskLogType.STDERR,"复核失败 / Review failed"+metrics+" code="+code);
                if (ex instanceof ReportAiFailure failure)
                    throw failure.context(Map.of("batch",i+1,"batches",batches.size(),"inputBytes",batch.bytes()));
                if (code.equals("REPORT_AI_OUTPUT_MISSING") || code.equals("REPORT_AI_OUTPUT_INVALID"))
                    throw new ReportAiFailure(code,Map.of("phase","VALIDATE_OUTPUT","batch",i+1,"batches",batches.size(),
                            "inputBytes",batch.bytes(),"retryable",code.endsWith("_MISSING"),
                            "message","复核批次 "+label+" 未生成有效的结果文件",
                            "messageEn","Review batch "+label+" did not produce a valid result file"));
                throw ex;
            }
            String progress=label+" ("+results.size()+"/"+total+")";
            context.progress(15+49*results.size()/total,"AI 复核完成 "+progress,"AI review completed "+progress);
        }
        // 非 KB 条目保持原翻译规则，只补齐一次，避免把其他批次的条目标成证据不足。
        var others=items.stream().filter(item->ExecutorEnhancementProjector.findingId(item).isBlank()).toList();
        results.addAll(ExecutorEnhancementTranslator.translate(others,mapper.createObjectNode(),mapper).results());
        return new ReportAiReviewRuntime.Reviewed(List.copyOf(results),Map.of(
                "execution","COMPLETED","protocol","executor-enhance.v1","novelFindings",novel.size(),
                "sourcePreparation",source.summary(),"sourceEvidenceLimited",limited,
                "batches",batches.size(),"restoredBatches",restored,"expected",total,"valid",total),
                List.copyOf(suggestions));
    }

    private ReviewBatchCheckpoints.Verified verify(ReviewBatchPlan.Batch batch,Set<String> all,JsonNode output)
            throws IOException {
        Set<String> current=new HashSet<>(), novel=new HashSet<>();
        for (var item:batch.items()) current.add(ExecutorEnhancementProjector.findingId(item));
        for (var row:output.path("findings")) {
            String id=row.path("id").asText();
            if (current.contains(id)) continue;
            if (all.contains(id)) throw ReportAiFailure.invalid("REPORT_AI_OUTPUT_INVALID");
            novel.add(id);
        }
        var result=ExecutorEnhancementTranslator.reviewed(batch.items(),output,mapper,source);
        return new ReviewBatchCheckpoints.Verified(result.results(),result.enhancements(),novel,
                (int)result.summary().get("sourceEvidenceLimited"));
    }
}
