package cn.rvport.backend.report.review;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.analysis.*;
import cn.rvport.backend.buildvalidation.*;
import cn.rvport.backend.dependency.DependencyAnalysisRepository;
import cn.rvport.backend.kb.KbScanContextService;
import cn.rvport.backend.project.runtime.*;
import cn.rvport.backend.task.TaskStatus;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReportInputSelectionPolicyTests {
    @Test void kbExcludesOnlyProvenFactsAndKeepsRawSnapshotAndZeroCandidateSource() {
        UUID run=UUID.randomUUID();
        when(sources.kb(project,revision,sourceEnv,4L,buildId)).thenReturn(Optional.of(
                Map.of("id",run,"status","SUCCEEDED","resultSchemaVersion","2.0")));
        var excluded=Map.<String,Object>of("id",UUID.randomUUID(),"severity","high","evidence",
                Map.of("conclusionStatus","inactive","actionable",false,"blocking",false));
        var hint=Map.<String,Object>of("id",UUID.randomUUID(),"severity","info","evidence",
                Map.of("conclusionStatus","complete","actionable",false,"blocking",false));
        var unknown=Map.<String,Object>of("id",UUID.randomUUID(),"severity","low","evidence",
                Map.of("conclusionStatus","unknown","actionable",false,"blocking",false));
        when(sources.findings("KB_FINDING",run)).thenReturn(List.of(excluded,hint,unknown));
        var result=policy.current(project);
        assertThat(result.sources().getFirst().findings()).containsExactly(excluded,hint,unknown);
        assertThat(result.candidates()).singleElement().satisfies(item->assertThat(item).containsEntry("sourceRefId",unknown.get("id")));
        assertThat(policy.identity(project).contextHash()).isEqualTo(result.contextHash());
        when(sources.findings("KB_FINDING",run)).thenReturn(List.of(excluded,hint));
        assertThat(policy.current(project).canGenerate()).isTrue();
        assertThat(policy.current(project).candidates()).isEmpty();
        assertThat(ReportInputSelectionPolicy.POLICY_VERSION).contains("kb-candidate-v1");
    }
    @Test void identityUsesSameSourceHashWithoutReadingAnyFindingOrMigrationPayload() {
        UUID kb=UUID.randomUUID(),migration=UUID.randomUUID();
        var kbRun=Map.<String,Object>of("id",kb,"status","SUCCEEDED","resultSchemaVersion","kb.v1");
        var migrationRun=Map.<String,Object>of("id",migration,"status","SUCCEEDED","resultSchemaVersion","migration.v2:4");
        when(sources.kb(project,revision,sourceEnv,4L,buildId)).thenReturn(Optional.of(kbRun));
        when(sources.migrationIdentity(project,revision)).thenReturn(Optional.of(migrationRun));
        var lightweight=policy.identity(project);
        assertThat(lightweight.canGenerate()).isTrue();assertThat(lightweight.candidates()).isEmpty();
        verify(sources,never()).findings(anyString(),any());verify(sources,never()).migration(any(),any());
        when(sources.migration(project,revision)).thenReturn(Optional.of(migrationRun));
        when(sources.findings("KB_FINDING",kb)).thenReturn(List.of(Map.of("id",UUID.randomUUID())));
        var detailed=policy.current(project);
        assertThat(lightweight.contextHash()).isEqualTo(detailed.contextHash());
        assertThat(detailed.candidates()).hasSize(1);
        when(contexts.current(project)).thenReturn(new KbScanContextService.Selection(project,null,null,4,null));
        assertThat(policy.identity(project).canGenerate()).isFalse();
    }
    @Test void migrationIsVersionedProvenanceAndNeverDuplicatesDefects() {
        UUID run=UUID.randomUUID();
        when(sources.migration(project,revision)).thenReturn(Optional.of(Map.of("id",run,"status","SUCCEEDED","resultSchemaVersion","migration.v2:1")));
        var first=policy.current(project);
        var source=first.sources().stream().filter(s->s.type().equals("AI_MIGRATION_RESULT")).findFirst().orElseThrow();
        assertThat(source.reasonCode()).isEqualTo("RESULT_PROVENANCE");assertThat(source.candidates()).isEmpty();assertThat(source.findings()).isEmpty();
        verify(sources,never()).findings("AI_MIGRATION_RESULT",run);
        when(sources.migration(project,revision)).thenReturn(Optional.of(Map.of("id",run,"status","SUCCEEDED","resultSchemaVersion","migration.v2:2")));
        assertThat(policy.current(project).contextHash()).isNotEqualTo(first.contextHash());
    }
    final UUID project=UUID.randomUUID(),revision=UUID.randomUUID(),sourceEnv=UUID.randomUUID(),targetEnv=UUID.randomUUID(),buildId=UUID.randomUUID();
    final KbScanContextService contexts=mock(KbScanContextService.class);
    final ProjectRuntimeEnvironmentRepository environments=mock(ProjectRuntimeEnvironmentRepository.class);
    final BuildValidationRepository builds=mock(BuildValidationRepository.class);
    final DependencyAnalysisRepository dependencies=mock(DependencyAnalysisRepository.class);
    final SpecializedBitcodeCapabilityResolver capabilities=mock(SpecializedBitcodeCapabilityResolver.class);
    final ReportSourceRepository sources=mock(ReportSourceRepository.class);
    final ReportInputSelectionPolicy policy=new ReportInputSelectionPolicy(contexts,environments,builds,dependencies,capabilities,sources);
    final BuildValidationRunView build=build(TaskStatus.SUCCEEDED);
    private BuildValidationRunView build(TaskStatus status) {
        return new BuildValidationRunView(buildId,project,UUID.randomUUID(),revision,sourceEnv,BuildValidationScope.SOURCE_ONLY,
                null,4L,null,null,null,null,null,null,status,null,null,null,null,null,null,null,Map.of(),Map.of());
    }
    @BeforeEach void setup() {
        when(contexts.current(project)).thenReturn(new KbScanContextService.Selection(project,revision,sourceEnv,4,build));
        when(environments.find(project)).thenReturn(Optional.of(new ProjectRuntimeEnvironmentView(project,sourceEnv,targetEnv,4,null,null,null)));
    }
    @Test void noSourceOrOnlyMissingRunsCannotGenerateAndReadsDoNotTriggerWork() {
        when(contexts.current(project)).thenReturn(new KbScanContextService.Selection(project,null,null,1,null));
        when(environments.find(project)).thenReturn(Optional.empty());
        var selected=policy.current(project);
        assertThat(selected.canGenerate()).isFalse(); assertThat(selected.sources()).hasSize(5);
        assertThat(selected.sources()).allMatch(s->!s.available() && s.reasonCode().equals("ANALYSIS_NOT_READY"));
        verifyNoInteractions(builds,dependencies,capabilities,sources);
    }
    @Test void successfulZeroFindingsIsEligibleAndStableContextIgnoresFailedTasks() {
        UUID run=UUID.randomUUID();
        when(sources.kb(project,revision,sourceEnv,4,buildId)).thenReturn(Optional.of(Map.of("id",run,"status","SUCCEEDED")));
        var first=policy.current(project); var second=policy.current(project);
        assertThat(first.canGenerate()).isTrue(); assertThat(first.candidates()).isEmpty();
        assertThat(first.contextHash()).isEqualTo(second.contextHash());
        when(sources.kb(project,revision,sourceEnv,4,buildId)).thenReturn(Optional.of(Map.of("id",UUID.randomUUID(),"status","SUCCEEDED")));
        assertThat(policy.current(project).contextHash()).isNotEqualTo(first.contextHash());
        when(contexts.current(project)).thenReturn(new KbScanContextService.Selection(project,revision,sourceEnv,4,build(TaskStatus.FAILED)));
        assertThat(policy.current(project).canGenerate()).isFalse();
    }
    @Test void selectsAllSourcesUsingTheirExactBuildEnvironmentArtifactAndSnapshotContext() {
        UUID srcSnapshot=UUID.randomUUID(),dstSnapshot=UUID.randomUUID(),depRun=UUID.randomUUID(),fpRun=UUID.randomUUID(),memRun=UUID.randomUUID();
        when(builds.findLatest(project,revision,sourceEnv,4L,BuildValidationScope.SOURCE_ONLY)).thenReturn(Optional.of(build));

        when(dependencies.findLatestSucceededSnapshotId(project,sourceEnv)).thenReturn(Optional.of(srcSnapshot));
        when(dependencies.findLatestSucceededSnapshotId(project,targetEnv)).thenReturn(Optional.of(dstSnapshot));
        when(sources.dependency(project,revision,targetEnv,4,buildId,srcSnapshot,dstSnapshot)).thenReturn(Optional.of(Map.of("id",depRun,"status","SUCCEEDED")));
        when(capabilities.resolve(buildId)).thenReturn(new SpecializedBitcodeCapability(SpecializedAnalysisMode.AST_BC_MIXED,"PARTIAL",2,1,1,"r",null,null,"set"));
        when(sources.specialized(project,revision,"FLOATING_POINT",buildId,4L,"AST_BC_MIXED","set")).thenReturn(Optional.of(Map.of("id",fpRun,"status","COMPLETE","resultSchemaVersion","2.0")));
        when(sources.specialized(project,revision,"MEMORY_ORDER",buildId,4L,"AST_BC_MIXED","set")).thenReturn(Optional.of(Map.of("id",memRun,"status","COMPLETE_WITH_RISK","resultSchemaVersion","1")));
        when(sources.findings("DEPENDENCY_RESULT",depRun)).thenReturn(List.of(
                finding("TARGET_INSTALLED","LOW"),finding("MISSING","HIGH"),finding("unrecognized","LOW"),finding("MISSING","unrecognized")));
        when(sources.findings("FLOATING_POINT_FINDING",fpRun)).thenReturn(List.of(Map.of("id",UUID.randomUUID(),"findingKind","FINDING")));
        when(sources.findings("MEMORY_ORDER_FINDING",memRun)).thenReturn(List.of(Map.of("id",UUID.randomUUID(),"findingKind","SOURCE_CANDIDATE")));
        var result=policy.current(project);
        assertThat(result.canGenerate()).isTrue(); assertThat(result.candidates()).hasSize(5);
        assertThat(result.sources().get(1).findings()).hasSize(4);
        assertThat(result.candidates().getLast()).containsEntry("findingKind","SOURCE_CANDIDATE");
        assertThat(result.sources().get(2).resultVersion()).isEqualTo("2.0");
        verify(sources).dependency(project,revision,targetEnv,4,buildId,srcSnapshot,dstSnapshot);
        verify(sources).specialized(project,revision,"MEMORY_ORDER",buildId,4L,"AST_BC_MIXED","set");
    }
    @Test void missingDependencySnapshotsOrTargetDoesNotFallBackToOldRun() {
        when(builds.findLatest(project,revision,sourceEnv,4L,BuildValidationScope.SOURCE_ONLY)).thenReturn(Optional.of(build));
        policy.current(project);
        verify(sources,never()).dependency(any(),any(),any(),anyLong(),any(),any(),any());
        when(dependencies.findLatestSucceededSnapshotId(project,sourceEnv)).thenReturn(Optional.of(UUID.randomUUID()));
        policy.current(project);
        verify(sources,never()).dependency(any(),any(),any(),anyLong(),any(),any(),any());
        when(environments.find(project)).thenReturn(Optional.of(new ProjectRuntimeEnvironmentView(project,sourceEnv,null,4,null,null,null)));
        assertThat(policy.current(project).canGenerate()).isFalse();
    }
    @Test void unfinishedAnalysisExposesStatusWithoutSupplyingIssuesOrInvalidatingSuccessfulFacts() {
        var run=UUID.randomUUID();
        for (String status:List.of("FAILED","PARTIAL","RUNNING")) {
            when(sources.kb(project,revision,sourceEnv,4,buildId)).thenReturn(Optional.of(Map.of("id",run,"status",status)));
            var source=policy.current(project).sources().getFirst();
            assertThat(source.available()).isFalse();
            assertThat(source.reasonCode()).isEqualTo("ANALYSIS_"+status);
            assertThat(source.status()).isEqualTo(status);
            verify(sources,never()).findings("KB_FINDING",run);
        }
    }
    @Test void publishedPartialZeroFindingsWithoutBuildIsEligibleAndUnrelatedEnvironmentDoesNotInvalidateIt() {
        UUID run = UUID.randomUUID();
        when(contexts.current(project)).thenReturn(new KbScanContextService.Selection(project, revision, null, 0, null));
        when(environments.find(project)).thenReturn(Optional.empty());
        when(sources.specialized(project, revision, "MEMORY_ORDER", null, null, null, null)).thenReturn(Optional.of(
                Map.of("id", run, "status", "PARTIAL", "resultJsonArtifactId", UUID.randomUUID(),
                        "summary", Map.of("missingEvidence", List.of("BITCODE_UNAVAILABLE")))));
        var first = policy.current(project);
        assertThat(first.canGenerate()).isTrue();
        // AI_MIGRATION_RESULT 作为第五类来源追加在末尾，按类型定位 MEMORY_ORDER 来源而不是按位置
        assertThat(first.sources().stream().filter(s->"MEMORY_ORDER_FINDING".equals(s.type())).findFirst().orElseThrow().status()).isEqualTo("PARTIAL");
        assertThat(first.candidates()).isEmpty();
        when(environments.find(project)).thenReturn(Optional.of(new ProjectRuntimeEnvironmentView(project,sourceEnv,targetEnv,999,null,null,null)));
        assertThat(policy.current(project).contextHash()).isEqualTo(first.contextHash());
        verify(builds, never()).findLatestSucceededSourceBuild(any(),any(),any(),any());
        verify(builds, never()).findLatestSucceededSourceBuildWithCompileDatabase(any(),any(),any(),any());
    }
    @Test void candidateEvidencePreservesCoverageAndMissingEvidenceWithoutCopyingOperationalFields() {
        UUID run = UUID.randomUUID(), finding = UUID.randomUUID();
        var evidence = Map.of("coverage",Map.of("plannedTuCount",2,"failedTuCount",1),
                "missingEvidence",List.of("BITCODE_UNAVAILABLE"),"analysisReasonCodes",List.of("source_failed"),
                "effectiveInputDigest","fixed-input");
        var summary = new LinkedHashMap<String,Object>(evidence);
        summary.put("durationMs",500);
        when(sources.kb(project,revision,sourceEnv,4,buildId)).thenReturn(Optional.of(Map.of(
                "id",run,"status","SUCCEEDED","summary",summary)));
        when(sources.findings("KB_FINDING",run)).thenReturn(List.of(Map.of("id",finding)));
        assertThat(policy.current(project).candidates().getFirst()).containsEntry("analysisEvidence",evidence);
        when(sources.kb(project,revision,sourceEnv,4,buildId)).thenReturn(Optional.of(Map.of(
                "id",run,"status","SUCCEEDED","summary",Map.of("durationMs",500))));
        assertThat(policy.current(project).candidates().getFirst()).doesNotContainKey("analysisEvidence");
    }
    @Test void completeStatusWithoutPublishedArtifactDoesNotSupplyCandidates() {
        when(sources.kb(project,revision,sourceEnv,4,buildId)).thenReturn(Optional.of(Map.of(
                "id",UUID.randomUUID(),"status","SUCCEEDED","resultAvailable",false)));
        assertThat(policy.current(project).canGenerate()).isFalse();
        verify(sources,never()).findings(any(),any());
    }
    private Map<String,Object> finding(String status,String risk) { return Map.of("id",UUID.randomUUID(),"targetMatchStatus",status,"riskLevel",risk); }

    @Test void v3CoverageManifestIsFrozenOnceAndLookupKeepsOnlyTheRelevantFile() {
        UUID run=UUID.randomUUID();
        var rows=new ArrayList<Object>();
        var local=Map.of("path","a.c","status","COMPLETE");
        rows.add(local);
        rows.add(Map.of("path","b.c","status","PARTIAL"));
        var coverage=Map.of("files",rows,"knownSourceFileCount",2);
        var summary=Map.of("coverage",coverage,"limitations",List.of("partial"));
        var input=new HashMap<String,Object>(Map.of("id",run,"status","SUCCEEDED",
                "resultSchemaVersion","3.0","summary",summary));
        when(sources.kb(project,revision,sourceEnv,4L,buildId)).thenReturn(Optional.of(input));
        when(sources.findings("KB_FINDING",run)).thenReturn(List.of(
                Map.of("id",UUID.randomUUID(),"filePath","a.c"),Map.of("id",UUID.randomUUID(),"filePath","other.c")));
        var current=policy.current(project);
        assertThat(current.sources().getFirst().execution()).containsEntry("summary",summary);
        var evidence=(Map<?,?>) current.candidates().getFirst().get("analysisEvidence");
        assertThat(evidence.get("fileCoverage")).isEqualTo(local);
        assertThat(evidence.get("limitations")).isEqualTo(List.of("partial"));
        var projected=(Map<?,?>) evidence.get("coverage");
        assertThat(projected.containsKey("files")).isFalse();
        assertThat(projected.get("knownSourceFileCount")).isEqualTo(2);
        assertThat(projected.get("manifestFileCount")).isEqualTo(2);
        assertThat(projected.get("manifestSha256").toString()).hasSize(64);
        assertThat(((Map<?,?>)current.candidates().getLast().get("analysisEvidence")).containsKey("fileCoverage")).isFalse();
        rows.removeLast();
        assertThat(policy.current(project).candidates().getFirst().get("analysisEvidence")).isNotEqualTo(evidence);
        rows.add(local);
        assertThatThrownBy(()->policy.current(project)).hasMessage("REPORT_COVERAGE_INVALID");
        rows.set(1,Map.of("unknown",1));
        assertThatThrownBy(()->policy.current(project)).hasMessage("REPORT_COVERAGE_INVALID");
        rows.set(1,"bad");
        assertThatThrownBy(()->policy.current(project)).hasMessage("REPORT_COVERAGE_INVALID");
        input.put("resultSchemaVersion","2.0");
        assertThat(policy.current(project).candidates().getFirst().get("analysisEvidence")).isEqualTo(summary);
        input.put("resultSchemaVersion","3.0");
        for(var variant:List.of(Map.of(),Map.of("coverage",1),Map.of("coverage",Map.of("other",1)))) {
            input.put("summary",variant);
            assertThat(policy.current(project).candidates()).hasSize(2);
        }
    }

}
