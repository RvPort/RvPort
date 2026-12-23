package cn.rvport.backend.report.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.Locale;
import org.springframework.stereotype.Component;

@Component
public class ReportReviewRenderer {
    private final ObjectMapper mapper;
    public ReportReviewRenderer(ObjectMapper mapper) { this.mapper=mapper; }
    public Map<String,Object> summary(ReportReviewManifest manifest) {
        // 已处置条目（MIGRATED / MIGRATION_NO_WORK）退出风险计数（loop change：报告反映"仍需处理"集合）
        var scanner=manifest.items().stream()
                .filter(item->item.origin().equals("SCANNER")&&!disposed(item)).toList();
        var allScanner=manifest.items().stream().filter(item->item.origin().equals("SCANNER")).toList();
        long candidates=scanner.stream().filter(this::unverified).count();
        Map<String,Object> summary=new LinkedHashMap<>();
        summary.put("rawFindingCount",manifest.selection().sources().stream().mapToInt(s->s.findings().size()).sum());
        summary.put("decisionItemCount",allScanner.size()); summary.put("formalRiskCount",scanner.size()-candidates);
        summary.put("unverifiedCandidateCount",candidates); summary.put("mode",manifest.mode().name());
        summary.put("policyVersion",manifest.policyVersion() == null ? "report-input-v2" : manifest.policyVersion());
        Map<String,Long> risks=new TreeMap<>();
        scanner.stream().filter(i->!unverified(i)).forEach(i->risks.merge(normalizedLevel(i),1L,Long::sum));
        summary.put("riskCounts",risks);
        // 旧展示契约字段：评估报告页统计卡与既有前端直接读取这些键，生成时一并计算。
        var code=scanner.stream().filter(i->"KB_FINDING".equals(i.sourceType())).toList();
        summary.put("migratedCount",allScanner.stream().filter(this::disposed).count());
        summary.put("migrationStateApplied",allScanner.stream().anyMatch(this::hasMigrationState));
        summary.put("codeFindingCount",code.size());
        summary.put("codeFileCount",code.stream().map(ReviewItemSnapshot::fileKey).filter(Objects::nonNull).distinct().count());
        summary.put("codeModuleCount",code.stream().map(i->moduleKeyOf(i.relativePath())).distinct().count());
        summary.put("dependencyAnalysisInputCount",scanner.stream().filter(i->"DEPENDENCY_RESULT".equals(i.sourceType())).count());
        summary.put("highRiskIssueCount",scanner.stream().filter(i->!unverified(i))
                .filter(i->List.of("CRITICAL","HIGH").contains(normalizedLevel(i))).count());
        return summary;
    }

    /** 与发布落库的模块推导保持一致：取相对路径的目录段，无路径为 UNLOCATED，根级文件为 "."。 */
    static String moduleKeyOf(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) return "UNLOCATED";
        return relativePath.contains("/") ? relativePath.substring(0, relativePath.lastIndexOf('/')) : ".";
    }

    private static String normalizedLevel(ReviewItemSnapshot item) {
        return Objects.toString(item.originalSnapshot().get("riskLevel"), "UNKNOWN").toUpperCase(Locale.ROOT);
    }
    public String overallRisk(ReportReviewManifest manifest) {
        var levels=manifest.items().stream().filter(i->i.origin().equals("SCANNER") && !unverified(i) && !disposed(i))
                .map(i->Objects.toString(i.originalSnapshot().get("riskLevel"),"UNKNOWN").toUpperCase(Locale.ROOT)).toList();
        return List.of("CRITICAL","HIGH","MEDIUM","LOW","INFO","COMMENT").stream().filter(levels::contains).findFirst().orElse("UNKNOWN");
    }
    public Map<String,Object> document(UUID report,ReportReviewManifest manifest,ReportAiReviewRuntime.Reviewed reviewed) {
        Map<String,Object> result=new LinkedHashMap<>(); result.put("schemaVersion","report-review.v2"); result.put("reportId",report);
        result.put("projectId",manifest.projectId()); result.put("sourceRevisionId",manifest.sourceRevisionId());
        if(manifest.sourceMetadata()!=null) result.putAll(manifest.sourceMetadata());
        result.put("displayEvidence",manifest.displayEvidence()==null?ReasonDescriptionResolver.snapshot(manifest.items(),manifest.selection()):manifest.displayEvidence());
        result.put("displayEvidenceOrigin",manifest.displayEvidence()==null?"READ_TIME":"SNAPSHOT");
        result.put("contextHash",manifest.contextHash()); result.put("mode",manifest.mode()); result.put("summary",summary(manifest));
        result.put("sources",sources(manifest));
        // 固定扫描事实与 AI 结论；人工工作台通过自己的版本和确认制品呈现。
        result.put("findings",manifest.items().stream().filter(item->item.origin().equals("SCANNER")).map(item->{
            Map<String,Object> value=new LinkedHashMap<>(); value.put("id",item.id()); value.put("sourceType",item.sourceType());
            value.put("sourceRunId",item.sourceRunId()); value.put("sourceRefId",item.sourceRefId()); value.put("original",item.originalSnapshot());
            value.put("title",item.title()); value.put("titleEn",item.titleEn()); value.put("fileKey",item.fileKey()); value.put("path",item.relativePath());
            value.put("startLine",item.startLine()); value.put("endLine",item.endLine()); return value;
        }).toList());
        result.put("aiSummary",reviewed.summary()); result.put("aiReviews",reviewed.results());
        result.put("enhancementSummary",enhancementSummary(manifest,reviewed));
        // 迁移结果段（loop change）：第五来源的运行摘要（无迁移时 unavailable，段仍存在供前端稳定消费）
        manifest.selection().sources().stream().filter(src->"AI_MIGRATION_RESULT".equals(src.type())).findFirst()
                .ifPresent(src->{
                    Map<String,Object> migration=new LinkedHashMap<>();
                    migration.put("available",src.available());
                    migration.put("runId",src.runId());
                    migration.put("status",src.status());
                    migration.put("itemCount",src.execution()==null?0:src.execution().getOrDefault("itemCount",0));
                    migration.put("doneCount",src.execution()==null?0:src.execution().getOrDefault("doneCount",0));
                    migration.put("pendingCount",src.execution()==null?0:src.execution().getOrDefault("pendingCount",0));
                    result.put("migrationResult",migration);
                });
        return result;
    }
    public List<Map<String,Object>> sources(ReportReviewManifest manifest) {
        return manifest.selection().sources().stream().map(source->{
            Map<String,Object> value=new LinkedHashMap<>(); value.put("type",source.type()); value.put("runId",source.runId());
            value.put("available",source.available()); value.put("status",source.status()); value.put("resultVersion",source.resultVersion());
            value.put("reasonCode",source.reasonCode()); value.put("rawFindingCount",source.findings().size());
            value.put("candidateCount",source.candidates().size());
            value.put("resultAvailable",source.available());
            value.put("analysisStatus",source.status());
            if(source.execution().get("latestExecution") instanceof Map<?,?> execution) {
                Map<String,Object> latest=new LinkedHashMap<>();
                for(String key:List.of("id","status","reasonCode")) if(execution.containsKey(key)) latest.put(key,execution.get(key));
                value.put("latestExecution",latest);
            }
            if(source.execution().get("summary") instanceof Map<?,?> evidence) {
                for(String field:List.of("inputOrigin","analysisMode","analysisComplete","coverage","assumptions",
                        "missingEvidence","limitations","analysisReasonCodes","analysisLayers",
                        "requestedInputDigest","effectiveInputDigest","sourceDigest","inputPlan"))
                    if(evidence.containsKey(field)) value.put(field,evidence.get(field));
            }
            if("MEMORY_ORDER_FINDING".equals(source.type()))
                value.put("dischargedCount",source.execution().getOrDefault("dischargedCount",0));
            return value;
        }).toList();
    }
    public byte[] json(Object document) {
        try { return mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(document); }
        catch(java.io.IOException ex) { throw new IllegalArgumentException("REPORT_DOCUMENT_INVALID",ex); }
    }
    public String html(Map<String,Object> document) {
        return htmlHeader(document)+escape(new String(json(document),java.nio.charset.StandardCharsets.UTF_8))+"</pre></html>";
    }
    private String htmlHeader(Map<String,Object> document) {
        String title=document.containsKey("confirmationId")?"已确认待修复清单 / Confirmed fix list":"结果评估报告 / Result assessment report";
        return "<!doctype html><html lang=\"zh-CN\"><meta charset=\"utf-8\"><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'\">"
                +"<title>"+title+"</title><style>body{font-family:sans-serif;margin:2rem}pre{white-space:pre-wrap;overflow-wrap:anywhere}</style>"
                +"<h1>"+title+"</h1><p>原始扫描与 AI 复核结果保持固定；人工确认清单独立版本化。 / Original findings and AI review are immutable; confirmed fix lists are versioned separately.</p><pre>"
                ;
    }

    /** 大文档经单一有界缓冲区写入临时文件，避免同时持有 JSON 字节、HTML 字符串和上传副本。 */
    cn.rvport.backend.artifact.StoredArtifactView storeDocument(
            cn.rvport.backend.artifact.StoredArtifactService artifacts,UUID project,UUID task,UUID report,
            String type,String mime,String extension,Map<String,?> summary,Map<String,Object> document,
            cn.rvport.backend.worker.TaskExecutionContext context) {
        var owner=cn.rvport.backend.artifact.StoredArtifactOwnerType.MIGRATION_REPORT;
        try {
            var file=java.nio.file.Files.createTempFile("rvport-review-","."+extension);
            try {
                try(var out=java.nio.file.Files.newBufferedWriter(file)) {
                    if ("html".equals(extension)) {
                        out.write(htmlHeader(document));
                        var escaped=new java.io.Writer(){
                            public void write(char[] buf,int off,int len) throws java.io.IOException {
                                out.write(escape(new String(buf,off,len)));
                            }
                            public void flush() throws java.io.IOException {out.flush();}
                            public void close() throws java.io.IOException {flush();}
                        };
                        mapper.writerWithDefaultPrettyPrinter().writeValue(escaped,document);
                        out.write("</pre></html>");
                    } else mapper.writerWithDefaultPrettyPrinter().writeValue(out,document);
                }
                if(java.nio.file.Files.size(file)<=262144) {
                    var command=new cn.rvport.backend.artifact.StoredArtifactCreateCommand(project,task,owner,report,
                            type,mime,java.nio.file.Files.readAllBytes(file),summary,extension);
                    return context==null?artifacts.store(command):artifacts.store(command,context);
                }
                return context==null?artifacts.storeLargeFile(project,task,owner,report,type,file,mime,summary,extension)
                        :artifacts.storeLargeFile(project,task,owner,report,type,file,mime,summary,extension,context);
            } finally { java.nio.file.Files.deleteIfExists(file); }
        } catch(java.io.IOException ex) {
            throw new IllegalStateException("REPORT_DOCUMENT_INVALID",ex);
        }
    }
    /** AI 增强节（发布时点内存推导，Ruling Task 7）：verdict 计数 + 被建议剔除的条目清单（透明可审计）。 */
    private Map<String,Object> enhancementSummary(ReportReviewManifest manifest,ReportAiReviewRuntime.Reviewed reviewed) {
        Map<String,Object> counts=new LinkedHashMap<>();
        for(EnhancementVerdict verdict:EnhancementVerdict.values())
            counts.put(verdict.name(),reviewed.enhancements().stream().filter(e->e.verdict()==verdict).count());
        Map<UUID,String> titles=new LinkedHashMap<>();
        for(var item:manifest.items()) titles.put(item.id(),item.title());
        List<Map<String,Object>> removed=reviewed.enhancements().stream()
                .filter(e->e.verdict()==EnhancementVerdict.REMOVE)
                .map(e->{
                    Map<String,Object> value=new LinkedHashMap<String,Object>();
                    value.put("itemId",e.itemId()); value.put("title",titles.getOrDefault(e.itemId(),""));
                    value.put("reason",e.reason()); value.put("reasonEn",e.reasonEn());
                    return value;
                }).toList();
        Map<String,Object> summary=new LinkedHashMap<>();
        summary.put("section","AI 增强"); summary.put("counts",counts); summary.put("removed",removed);
        return summary;
    }
    /** 条目已由迁移处置（MIGRATED / MIGRATION_NO_WORK，已决事项 1）——退出风险计数。 */
    private boolean disposed(ReviewItemSnapshot item) {
        Object state = item.originalSnapshot() == null ? null : item.originalSnapshot().get("migrationState");
        return "MIGRATED".equals(state) || "MIGRATION_NO_WORK".equals(state);
    }

    private boolean hasMigrationState(ReviewItemSnapshot item) {
        return item.originalSnapshot() != null && item.originalSnapshot().get("migrationState") != null;
    }

    private boolean unverified(ReviewItemSnapshot item) {
        return List.of("SOURCE_CANDIDATE","INCONCLUSIVE").contains(Objects.toString(item.originalSnapshot().get("findingKind"),""));
    }
    private String escape(String value) { return value.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;"); }
}
