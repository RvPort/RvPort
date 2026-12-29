package cn.rvport.backend.report.review;

import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.agentruntime.AgentModelRuntimeConfig;
import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.modelprofile.ModelExecutionSelection;
import cn.rvport.backend.modelprofile.ModelProfileService;
import cn.rvport.backend.task.TaskLogType;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * AI_ENHANCED 报告复核运行时：执行器容器执行 riscv-enhance-scan 技能，
 * 产物翻译回 Reviewed。旧 worker 内沙箱批处理链已随执行器改道移除
 * （生产装配下 executor runtime 必然装配，沙箱路径不可达）。
 */
@Service
public class ReportAiReviewRuntime {

    private cn.rvport.backend.ai.enhancement.AiEnhancementScanRuntime executorRuntime;
    private AiMigrationExecutorProperties executorProperties;
    private final ReportAiBudget budget;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setExecutorRuntime(cn.rvport.backend.ai.enhancement.AiEnhancementScanRuntime runtime,
            AiMigrationExecutorProperties properties) {
        this.executorRuntime=runtime; this.executorProperties=properties;
    }
    public record Reviewed(List<AiReviewValidator.Result> results,Map<String,Object> summary,List<ReportEnhancementSuggestion> enhancements,boolean enhancementsIncomplete) {
        public Reviewed(List<AiReviewValidator.Result> results,Map<String,Object> summary) { this(results,summary,List.of(),false); }
        public Reviewed(List<AiReviewValidator.Result> results,Map<String,Object> summary,List<ReportEnhancementSuggestion> enhancements) { this(results,summary,enhancements,false); }
    }
    private final ModelProfileService models;
    private final StoredArtifactService artifacts;
    private final ObjectMapper mapper;
    private final org.jooq.DSLContext dsl;
    private final ReportSourcePreparation sources;
    public ReportAiReviewRuntime(ModelProfileService models,StoredArtifactService artifacts,ObjectMapper mapper) {
        this(models,artifacts,mapper,null);
    }
    ReportAiReviewRuntime(ModelProfileService models,StoredArtifactService artifacts,
            ObjectMapper mapper,org.jooq.DSLContext dsl) {
        this(models,artifacts,mapper,dsl,new ReportSourcePreparation(artifacts,null,null,mapper),ReportAiBudget.defaults());
    }
    @org.springframework.beans.factory.annotation.Autowired
    public ReportAiReviewRuntime(ModelProfileService models,StoredArtifactService artifacts,
            ObjectMapper mapper,org.jooq.DSLContext dsl,ReportSourcePreparation sources,ReportAiBudget budget) {
        this.budget=budget;
        this.sources=sources;
        this.models=models;this.artifacts=artifacts;this.mapper=mapper;this.dsl=dsl;
    }
    public AgentModelRuntimeConfig resolveExecution(ModelExecutionSelection selection,UUID actor,UUID project) {
        if(selection==null)throw ModelExecutionSelection.missing();selection.requireActor(actor);
        return models.resolveExecution(actor,project,selection.modelProfileId(),selection.agentRuntimeId());
    }
    public Reviewed run(ReportReviewManifest manifest,ModelExecutionSelection selection,TaskExecutionContext context) throws IOException,InterruptedException {
        if(manifest.mode()==ReportMode.STANDARD)return new Reviewed(List.of(),Map.of("execution","STANDARD","expected",0,"valid",0,"skippedInheritedExcluded",0));
        // AI_ENHANCED 执行器改道：riscv-enhance-scan 技能在执行器容器运行（无 Landlock 依赖），
        // 产出 scan-result-enhanced.json 翻译回 Reviewed。
        if(executorRuntime==null || executorProperties==null) throw new IOException("REPORT_AI_EXECUTOR_UNAVAILABLE");
        var config=resolveExecution(selection,context.task().createdBy(),manifest.projectId());
        var audit=selection.attemptAudit(config);
        context.log(TaskLogType.STDOUT,audit);
        return runViaExecutor(manifest,config,context,audit);
    }
    private Reviewed runViaExecutor(ReportReviewManifest manifest,AgentModelRuntimeConfig config,TaskExecutionContext context,String audit) throws IOException,InterruptedException {
        context.throwIfCancellationRequested();
        // 在 Worker 的共享卷内准备。AiEnhancementScanRuntime 将前缀转换为 daemon 可见路径。
        var parent=java.nio.file.Files.createDirectories(java.nio.file.Path.of(executorProperties.workspaceRoot()));
        var workspace=java.nio.file.Files.createDirectory(parent.resolve("enhance-report-"+UUID.randomUUID()));
        try (java.io.Closeable cleanup=()->ReportSourceMaterializer.remove(workspace)) {
            // 投影：manifest SCANNER/KB_FINDING 条目 → v2 findings；骨架取 KB 原产 scan-result.json
            // （技能 --input-only 预检要求 scan/project/diagnostics 顶层键——纯合成文档会被拒收 INPUT_INVALID）
            if(manifest.items().stream().allMatch(item -> ExecutorEnhancementProjector.findingId(item).isBlank())) {
                return new Reviewed(List.of(),Map.of("execution","NOT_REQUIRED","expected",0,"valid",0,
                        "skippedInheritedExcluded",manifest.items().size()),List.of());
            }
            var baseResult=loadBaseScanResult(manifest.items(),context);
            java.nio.file.Files.createDirectories(workspace.resolve("input"));
            var reader=new cn.rvport.backend.kb.KbEvidenceReader(dsl,mapper);
            java.nio.file.Files.createDirectory(workspace.resolve("baseline"));
            var prepared=sources.prepare(manifest,workspace,context);
            var plan=new ReviewBatchPlan(mapper,baseResult,budget,context);
            var spool=java.nio.file.Files.createDirectory(workspace.resolve("private")).resolve("projection.json");
            ExecutorEnhancementProjector.write(manifest.items(),mapper,baseResult,reader,spool,prepared,plan);
            var ids=new cn.rvport.backend.ai.enhancement.AiEnhancementScanRuntime.UUIDs(context.task().id(),context.attemptId(),true);
            var modelEnv=Map.of(
                    "API_KEY",config.model().apiKey()==null?"":config.model().apiKey(),
                    "MODEL",config.model().model()==null?"":config.model().model(),
                    "BASE_URL",config.model().baseUrl()==null?"":config.model().baseUrl(),
                    "AI_MIGRATION_SKILL_PATH",cn.rvport.backend.ai.enhancement.AiEnhancementScanRuntime.ENHANCE_SKILL_PATH);
            var checkpoints=new ReviewBatchCheckpoints(dsl,mapper,context,audit,executorProperties.image(),
                    (String)prepared.summary().get("metadataSha256"));
            return new ReportBatchReview(mapper,budget,context,prepared,checkpoints).run(plan,spool,manifest.items(),
                    ()->executorRuntime.execute(workspace,ids,context,
                            cn.rvport.backend.ai.migration.executor.ExecutorContainerService.CancellationToken.none(),modelEnv));
        }
    }

    /** 条目来源 KB 扫描的原产 SCAN_RESULT_JSON（投影骨架）；不可得时返回 null（合成骨架降级）。 */
    private JsonNode loadBaseScanResult(List<ReviewItemSnapshot> items,TaskExecutionContext context) throws IOException {
        if(dsl==null) return null; // 降级构造器（测试）：合成骨架（技能预检会拒收，行为显式）
        for(var item:items) {
            if(!"SCANNER".equals(item.origin()) || !"KB_FINDING".equals(item.sourceType()) || item.sourceRunId()==null) continue;
            try {
                var row=dsl.fetchOne("""
                        select stored_artifact_id from kb_scan_artifacts
                        where scan_run_id=? and artifact_type='SCAN_RESULT_JSON' and stored_artifact_id is not null
                        """,item.sourceRunId());
                if(row==null) continue;
                try(var input=artifacts.download(row.get("stored_artifact_id",UUID.class)).resource().getInputStream()) {
                    return ExecutorEnhancementProjector.skeleton(input,mapper);
                }
            } catch(IOException downloadFailed) {
                context.log(TaskLogType.STDERR,"KB 原产产物读取失败，投影退回合成骨架 / KB artifact unavailable; falling back to synthetic skeleton");
            }
        }
        return null;
    }
}
