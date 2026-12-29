package cn.rvport.backend.report.review;

import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.*;
import org.jooq.DSLContext;

/** SQL 只保存校验后的结论及建议，不保存源码、模型原始响应或凭据。 */
final class ReviewBatchCheckpoints {
    record Verified(List<AiReviewValidator.Result> results, List<ReportEnhancementSuggestion> suggestions,
                    Set<String> novelIds, int limited) {
        void validate(ReviewBatchPlan.Batch batch) throws IOException {
            var expected=batch.items().stream().map(ReviewItemSnapshot::id).sorted().toList();
            if (!expected.equals(results.stream().map(AiReviewValidator.Result::inputId).sorted().toList())
                    || !expected.equals(suggestions.stream().map(ReportEnhancementSuggestion::itemId).sorted().toList()))
                throw ReportAiFailure.invalid("REPORT_AI_REVIEW_INCOMPLETE");
        }
    }

    private final DSLContext db;
    private final ObjectMapper mapper;
    private final TaskExecutionContext context;
    private final String configuration;

    ReviewBatchCheckpoints(DSLContext db, ObjectMapper mapper, TaskExecutionContext context,
                           String audit, String image, String metadataDigest) throws IOException {
        this.db=db;
        this.mapper=mapper;
        this.context=context;
        configuration=SourceSelection.hash(mapper.writeValueAsBytes(List.of("executor-batch-v1",audit,image,metadataDigest)));
    }

    Verified load(int index, String digest) throws IOException {
        var row=db.fetchOne("""
                select results::text as payload from report_ai_review_checkpoints
                where task_id=? and plan_digest=? and configuration_digest=? and batch_index=?
                """,context.task().id(),digest,configuration,index);
        if (row==null) return null;
        var values=mapper.readValue(row.get("payload",String.class),Verified[].class);
        if (values.length!=1) throw ReportAiFailure.invalid("REPORT_AI_OUTPUT_INVALID");
        return values[0];
    }

    void save(int index, String digest, Verified verified) throws IOException {
        String json=mapper.writeValueAsString(List.of(verified));
        context.publish(()->db.execute("""
                insert into report_ai_review_checkpoints(task_id,plan_digest,configuration_digest,batch_index,results)
                values(?,?,?,?,?::jsonb)
                """,context.task().id(),digest,configuration,index,json));
    }
}
