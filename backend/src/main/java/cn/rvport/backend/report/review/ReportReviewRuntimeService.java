package cn.rvport.backend.report.review;

import cn.rvport.backend.archive.ArchiveCandidateRegistrar;
import cn.rvport.backend.artifact.*;
import cn.rvport.backend.report.*;
import cn.rvport.backend.task.TaskLogType;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.worker.TaskAttemptLostException;
import cn.rvport.backend.worker.TaskCancelledException;
import cn.rvport.backend.worker.TaskExecutionContext;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class ReportReviewRuntimeService {
    private final ReportRepository reports;
    private final ReviewWorkspaceRepository reviews;
    private final ReportAiReviewRuntime ai;
    private final ReportReviewRenderer renderer;
    private final StoredArtifactService artifacts;
    private final ReportReviewPublication publication;
    private final ArchiveCandidateRegistrar archives;
    public ReportReviewRuntimeService(ReportRepository reports,ReviewWorkspaceRepository reviews,
            ReportAiReviewRuntime ai,ReportReviewRenderer renderer,StoredArtifactService artifacts,ReportReviewPublication publication,
            ArchiveCandidateRegistrar archives) {
        this.reports=reports; this.reviews=reviews; this.ai=ai; this.renderer=renderer; this.artifacts=artifacts;
        this.publication=publication; this.archives=archives;
    }
    public void generate(ReportGenerateInput input,TaskExecutionContext context) {
        if(input==null || input.reportId()==null || !Objects.equals(input.projectId(),context.task().projectId()))
            throw new IllegalArgumentException("REPORT_TASK_INPUT_INVALID");
        var report=reports.findById(input.reportId()).orElseThrow();
        var manifest=reviews.manifest(report.id());
        if(!report.taskId().equals(context.task().id()) || !report.projectId().equals(input.projectId())
                || !report.sourceRevisionId().equals(input.sourceRevisionId()) || !report.generatedBy().equals(context.task().createdBy())
                || !manifest.projectId().equals(report.projectId()) || !manifest.sourceRevisionId().equals(report.sourceRevisionId()))
            throw new IllegalArgumentException("REPORT_TASK_IDENTITY_MISMATCH");
        if(!report.generatedBy().equals(input.configurationUserId())
                || !reviews.matchesExecution(report.id(),input.configurationUserId(),input.modelExecution()))
            throw cn.rvport.backend.modelprofile.ModelExecutionSelection.missing();
        if(report.status()==TaskStatus.SUCCEEDED && reviews.draft(report.id()).isPresent()) return;
        UUID publicationNonce=UUID.randomUUID();
        context.publish(()->reports.updateStatus(report.id(),TaskStatus.RUNNING,Map.of("phase","REVIEW")));
        boolean completed=false;
        try {
            context.progress(10,"读取固定分析输入 / Reading fixed analysis inputs");
            var reviewed=ai.run(manifest,input.modelExecution(),context);
            context.progress(65,"生成固定报告制品 / Rendering immutable report artifacts");
            var summary=renderer.summary(manifest);
            var document=renderer.document(report.id(),manifest,reviewed);
            var json=store(report,ReportDownloadFormat.JSON,document,summary,context);
            var html=store(report,ReportDownloadFormat.HTML,document,summary,context);
            context.throwIfCancellationRequested();
            var published=context.publish(()->publication.publish(report.id(),manifest,reviewed,summary,renderer.overallRisk(manifest),publicationNonce));
            completed=true;
            try { context.publish(()->{ archives.registerMigrationReport(published,summary,List.of(json,html)); return null; }); }
            catch(TaskAttemptLostException ex) { throw ex; }
            catch(RuntimeException ex) { context.log(TaskLogType.STDERR,"报告已生成，归档候选登记失败 / Report generated; archive registration failed"); }
            context.progress(95,"结果报告生成完成 / Result report generated");
        } catch(TaskAttemptLostException ex) { throw ex; }
        catch(Exception ex) {
            if(completed) return;
            // 进程树已由执行边界回收；取消终态由 Worker 的独立终态收敛服务处理，不绕过 attempt 围栏。
            if(ex instanceof TaskCancelledException cancelled)throw cancelled;
            if(ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                throw new TaskCancelledException("报告 AI 执行已中断 / Report AI execution interrupted");
            }
            String code=ex instanceof cn.rvport.backend.common.error.ApiException api?api.code():safeCode(ex.getMessage());
            if(ex instanceof ReportAiFailure typed && "SOURCE_PREPARE".equals(typed.diagnostics().get("phase")))
                code=typed.getMessage();
            TaskStatus status=TaskStatus.FAILED;
            var failure=new LinkedHashMap<String,Object>();failure.put("errorCode",code);failure.put("attemptId",context.attemptId());
            if(ex instanceof ReportAiFailure typed) {
                typed.context(Map.of("taskId",context.task().id(),"reportId",report.id(),"attemptId",context.attemptId()));
                failure.put("diagnostics",typed.diagnostics());
            }
            if(ex instanceof ReportAiExecutionFailure execution) {
                execution.context(Map.of("taskId",context.task().id(),"reportId",report.id(),"attemptId",context.attemptId()));
                try {context.log(TaskLogType.STDERR,"REPORT_AI_EXECUTION_FAILURE "+new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(execution.diagnostics())+"\n");}
                catch(TaskAttemptLostException lost) {throw lost;}
                catch(Exception logging) {execution.secondary("LOG_PERSISTENCE");}
                failure.put("diagnostics",execution.diagnostics());
            }
            try {context.publish(()->{
                reports.updateStatus(report.id(),status,failure);
                var failedReview=new LinkedHashMap<>(failure);failedReview.remove("attemptId");failedReview.put("execution","FAILED");
                reviews.finish(report.id(),"NOT_PUBLISHED",failedReview); return null;
            });} catch(TaskAttemptLostException lost) {throw lost;}
            catch(RuntimeException persistence) {
                if(ex instanceof ReportAiExecutionFailure execution)execution.secondary("REPORT_PERSISTENCE");
                else throw persistence;
            }
            if(ex instanceof ReportAiExecutionFailure execution)
                throw new cn.rvport.backend.task.TaskExecutionException(code,
                        execution.diagnostics().get("message")+" / "+execution.diagnostics().get("messageEn"),execution);
            if("REPORT_AI_SANDBOX_UNAVAILABLE".equals(code))
                throw new cn.rvport.backend.task.TaskExecutionException(code,
                        "报告 AI 执行沙箱不可用 / The report AI execution sandbox is unavailable",ex);
            if(ex instanceof ReportAiFailure typed) {
                context.log(TaskLogType.STDERR,"REPORT_AI_FAILURE "+code+" "+typed.diagnostics());
                throw new cn.rvport.backend.task.TaskExecutionException(code,
                        typed.diagnostics().get("message")+" / "+typed.diagnostics().get("messageEn"),typed);
            }
            if(code.equals("REPORT_AI_TIMEOUT") || code.equals("REPORT_AI_EXECUTION_FAILED"))
                throw new cn.rvport.backend.task.TaskExecutionException(code,"报告 AI 执行暂未成功 / Report AI execution did not succeed",ex);
            throw new IllegalStateException(code,ex);
        }
    }
    private StoredArtifactView store(ReportView report,ReportDownloadFormat format,Map<String,Object> document,Map<String,Object> summary,TaskExecutionContext context) {
        return renderer.storeDocument(artifacts,report.projectId(),report.taskId(),report.id(),format.artifactType(),
                format.contentType(),format.extension(),summary,document,context);
    }
    private String safeCode(String value) {
        return value!=null && value.matches("(?:REPORT|SOURCE)_[A-Z_]+")?value:"REPORT_GENERATION_FAILED";
    }
}
