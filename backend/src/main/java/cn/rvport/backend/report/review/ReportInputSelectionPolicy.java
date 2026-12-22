package cn.rvport.backend.report.review;

import cn.rvport.backend.analysis.SpecializedBitcodeCapability;
import cn.rvport.backend.analysis.SpecializedBitcodeCapabilityResolver;
import cn.rvport.backend.buildvalidation.BuildValidationRepository;
import cn.rvport.backend.buildvalidation.BuildValidationRunView;
import cn.rvport.backend.dependency.DependencyAnalysisRepository;
import cn.rvport.backend.dependency.DependencyRiskLevel;
import cn.rvport.backend.dependency.DependencyTargetMatchStatus;
import cn.rvport.backend.kb.KbScanContextService;
import cn.rvport.backend.project.runtime.ProjectRuntimeEnvironmentRepository;
import cn.rvport.backend.project.runtime.ProjectRuntimeEnvironmentView;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReportInputSelectionPolicy {
    public static final String POLICY_VERSION="report-input-v3:" + cn.rvport.backend.kb.KbCandidatePolicy.VERSION;
    private final KbScanContextService contexts;
    private final ProjectRuntimeEnvironmentRepository environments;
    private final BuildValidationRepository builds;
    private final DependencyAnalysisRepository dependencies;
    private final SpecializedBitcodeCapabilityResolver capabilities;
    private final ReportSourceRepository sources;
    public ReportInputSelectionPolicy(KbScanContextService contexts, ProjectRuntimeEnvironmentRepository environments,
            BuildValidationRepository builds, DependencyAnalysisRepository dependencies,
            SpecializedBitcodeCapabilityResolver capabilities, ReportSourceRepository sources) {
        this.contexts=contexts; this.environments=environments; this.builds=builds; this.dependencies=dependencies;
        this.capabilities=capabilities; this.sources=sources;
    }
    public record Source(String type, UUID runId, String status, String resultVersion, String reasonCode,
            Map<String,Object> execution, List<Map<String,Object>> findings, List<Map<String,Object>> candidates) {
        public boolean available() { return runId!=null; }
    }
    public record Selection(UUID projectId, UUID sourceRevisionId, String contextHash, List<Source> sources) {
        public boolean canGenerate() { return sourceRevisionId!=null && sources.stream().anyMatch(Source::available); }
        public List<Map<String,Object>> candidates() { return sources.stream().flatMap(s->s.candidates().stream()).toList(); }
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Selection current(UUID project) {
        return select(project,true);
    }

    /** 当前输入身份不需要逐项证据；与生成使用同一来源选择及哈希规则。 */
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Selection identity(UUID project) {
        return select(project,false);
    }

    private Selection select(UUID project,boolean details) {
        var kb=contexts.current(project);
        var runtime=environments.find(project).orElseGet(()->ProjectRuntimeEnvironmentView.empty(project));
        UUID revision=kb.sourceRevisionId();
        List<Source> selected=new ArrayList<>();
        selected.add(source("KB_FINDING",revision == null ? Optional.empty() : sources.kb(project,revision,
                kb.ready() ? kb.sourceEnvironmentId() : null, kb.runtimeEnvironmentVersion(),kb.ready() ? kb.build().id() : null),details));
        BuildValidationRunView dependencyBuild=null, specializedBuild=null;
        if(revision!=null && runtime.sourceEnvironmentId()!=null) {
            dependencyBuild=builds.findLatest(project,revision,runtime.sourceEnvironmentId(),runtime.version(),
                    cn.rvport.backend.buildvalidation.BuildValidationScope.SOURCE_ONLY)
                    .filter(build -> build.status() == cn.rvport.backend.task.TaskStatus.SUCCEEDED
                            && build.buildScope() == cn.rvport.backend.buildvalidation.BuildValidationScope.SOURCE_ONLY
                            && project.equals(build.projectId()) && revision.equals(build.sourceRevisionId())
                            && runtime.sourceEnvironmentId().equals(build.environmentId())
                            && java.util.Objects.equals(runtime.version(), build.environmentConfigVersion())).orElse(null);
            specializedBuild=dependencyBuild;
        }
        Optional<Map<String,Object>> dependency=Optional.empty();
        UUID sourceSnapshot=null,targetSnapshot=null;
        if(dependencyBuild!=null && runtime.targetEnvironmentId()!=null) {
            sourceSnapshot=dependencies.findLatestSucceededSnapshotId(project,runtime.sourceEnvironmentId()).orElse(null);
            targetSnapshot=dependencies.findLatestSucceededSnapshotId(project,runtime.targetEnvironmentId()).orElse(null);
            if(sourceSnapshot!=null && targetSnapshot!=null) dependency=sources.dependency(project,revision,
                    runtime.targetEnvironmentId(),runtime.version(),dependencyBuild.id(),sourceSnapshot,targetSnapshot);
        }
        selected.add(source("DEPENDENCY_RESULT",dependency,details));
        SpecializedBitcodeCapability capability=specializedBuild==null?null:capabilities.resolve(specializedBuild.id());
        for(String analyzer:List.of("FLOATING_POINT","MEMORY_ORDER")) {
            selected.add(source(analyzer+"_FINDING",revision == null ? Optional.empty() : sources.specialized(project,revision,
                    analyzer,specializedBuild == null ? null : specializedBuild.id(),specializedBuild == null ? null : runtime.version(),
                    capability == null ? null : capability.mode().name(),capability == null ? null : capability.artifactSetId()),details));
        }
        // 迁移结果作为第五类来源（loop change）：最新 SUCCEEDED 运行（无则 unavailable，不阻塞报告生成）
        selected.add(source("AI_MIGRATION_RESULT",revision==null?Optional.empty():
                details?sources.migration(project,revision):sources.migrationIdentity(project,revision),details));
        String identity=POLICY_VERSION+"|"+project+"|"+revision;
        for(Source source:selected) identity+="|"+source.type()+":"+source.runId()+":"+source.resultVersion();
        return new Selection(project,revision,SourceSelection.hash(identity.getBytes(StandardCharsets.UTF_8)),List.copyOf(selected));
    }

    private Source source(String type, Optional<Map<String,Object>> selected,boolean details) {
        if(selected.isEmpty()) return new Source(type,null,null,null,"ANALYSIS_NOT_READY",Map.of(),List.of(),List.of());
        Map<String,Object> run=selected.get();
        UUID id=UUID.fromString(run.get("id").toString());
        String status=string(run.get("status"));
        if (!java.util.Set.of("SUCCEEDED","COMPLETE","COMPLETE_WITH_RISK","PARTIAL").contains(status)
                || Boolean.FALSE.equals(run.get("resultAvailable"))
                || ("PARTIAL".equals(status) && run.get("resultJsonArtifactId") == null)) {
            return new Source(type,null,status,null,"ANALYSIS_"+status,
                    java.util.Collections.unmodifiableMap(new LinkedHashMap<>(run)),List.of(),List.of());
        }
        if("AI_MIGRATION_RESULT".equals(type))return new Source(type,id,status,string(run.get("resultSchemaVersion")),"RESULT_PROVENANCE",
                java.util.Collections.unmodifiableMap(new LinkedHashMap<>(run)),List.of(),List.of());
        if(!details)return new Source(type,id,status,string(run.get("resultSchemaVersion")),"ANALYSIS_READY",
                java.util.Collections.unmodifiableMap(new LinkedHashMap<>(run)),List.of(),List.of());
        List<Map<String,Object>> findings=sources.findings(type,id);
        List<Map<String,Object>> candidates=new ArrayList<>();
        var coverage=CoverageIndex.create(type,run);
        for(Map<String,Object> finding:findings) {
            if (type.equals("KB_FINDING") && !cn.rvport.backend.kb.KbCandidatePolicy.candidate(finding)) continue;
            var candidate=new LinkedHashMap<>(finding);
            if(type.equals("DEPENDENCY_RESULT")) {
                var decision=DependencyReviewPolicy.decide(enumValue(DependencyTargetMatchStatus.class,finding.get("targetMatchStatus")),
                        enumValue(DependencyRiskLevel.class,finding.get("riskLevel")),string(finding.get("providerVersionStatus")),
                        string(finding.get("versionEvidenceConfidence")));
                if(!decision.included()) continue;
                candidate.put("dependencyDecision",decision);
            }
            candidate.put("resultVersion",run.get("resultSchemaVersion"));
            candidate.put("sourceType",type); candidate.put("sourceRunId",id);
            candidate.put("sourceRefId",finding.get("id"));
            if (run.get("summary") instanceof Map<?, ?> summary) {
                Map<String,Object> evidence = new LinkedHashMap<>();
                for (String key : List.of("effectiveInputDigest", "inputOrigin", "coverage", "assumptions",
                        "missingEvidence", "limitations", "analysisReasonCodes", "analysisLayers")) {
                    if (summary.containsKey(key)) evidence.put(key, summary.get(key));
                }
                if (coverage!=null) coverage.project(evidence,finding.get("filePath"));
                if (!evidence.isEmpty()) candidate.put("analysisEvidence", java.util.Collections.unmodifiableMap(evidence));
            }
            candidates.add(java.util.Collections.unmodifiableMap(candidate));
        }
        return new Source(type,id,string(run.get("status")),string(run.get("resultSchemaVersion")),null,
                java.util.Collections.unmodifiableMap(new LinkedHashMap<>(run)),List.copyOf(findings),List.copyOf(candidates));
    }
    // 完整文件清单只在 Source.execution 保留一次。全清单摘要参与继承判定，
    // 避免对每个候选重复规范化、哈希、入库及导出其他文件的覆盖记录。
    private record CoverageIndex(Map<String,Object> summary, Map<String,Object> files) {
        private static final com.fasterxml.jackson.databind.ObjectWriter ORDERED =
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .writer(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

        static CoverageIndex create(String type, Map<String,Object> run) {
            if (!"KB_FINDING".equals(type) || !"3.0".equals(run.get("resultSchemaVersion"))
                    || !(run.get("summary") instanceof Map<?,?> source)
                    || !(source.get("coverage") instanceof Map<?,?> coverage)
                    || !(coverage.get("files") instanceof List<?> rows)) return null;
            var summary=new LinkedHashMap<String,Object>();
            coverage.forEach((k,v)->summary.put(k.toString(),v));
            summary.remove("files");
            summary.put("manifestFileCount",rows.size());
            try {
                var digest=cn.rvport.backend.kb.KbEvidenceRows.digest();
                ORDERED.writeValue(new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(),digest),rows);
                summary.put("manifestSha256",java.util.HexFormat.of().formatHex(digest.digest()));
            } catch(java.io.IOException error) {
                throw new IllegalStateException("REPORT_COVERAGE_INVALID",error);
            }
            var indexed=new java.util.HashMap<String,Object>();
            for(Object row:rows) {
                if (!(row instanceof Map<?,?> item) || !(item.get("path") instanceof String path)
                        || indexed.putIfAbsent(path,item)!=null)
                    throw new IllegalStateException("REPORT_COVERAGE_INVALID");
            }
            return new CoverageIndex(java.util.Collections.unmodifiableMap(summary),indexed);
        }

        void project(Map<String,Object> evidence,Object path) {
            evidence.put("coverage",summary);
            Object file=files.get(path);
            if (file!=null) evidence.put("fileCoverage",file);
        }
    }

    private static String string(Object value) { return value==null?null:value.toString(); }
    private static <T extends Enum<T>> T enumValue(Class<T> type,Object value) {
        try { return value==null?null:Enum.valueOf(type,value.toString()); }
        catch(IllegalArgumentException ex) { return null; }
    }
}
