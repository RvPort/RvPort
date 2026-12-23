package cn.rvport.backend.kb.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import cn.rvport.backend.task.*;
import cn.rvport.backend.worker.*;
import cn.rvport.backend.kb.*;
import com.fasterxml.jackson.databind.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class KbScanFailureTests {
    @Test void sharedToolFixtureSurvivesOnlyTheBackendSafeProjection() throws Exception {
        try(var input=getClass().getResourceAsStream("/kb-diagnostic-v1.json")) {
            var record=mapper.readTree(input);
            var failure=failure(null,2,false,List.of(record),false);
            assertThat(failure.errorCode()).isEqualTo("ANALYSIS_MEMORY_BUDGET_EXCEEDED");
            assertThat(failure.diagnostics()).containsEntry("lastObservedFile","src/vector.c")
                    .containsEntry("memoryLimitApplied",true).containsEntry("effectiveAddressSpaceLimitBytes",2147483648L);
            failure.persistenceIncomplete();assertThat(failure.diagnostics()).containsEntry("diagnosticPersistence","PARTIAL");
        }
    }
    private final ObjectMapper mapper = new ObjectMapper();
    private final TaskExecutionContext context = mock(TaskExecutionContext.class);
    private final UUID project = UUID.randomUUID(), task = UUID.randomUUID(), attempt = UUID.randomUUID(), source = UUID.randomUUID();
    private final KbScanView run = new KbScanView(UUID.randomUUID(), project, task, source, null, Map.of(), TaskStatus.RUNNING, Map.of(), null, null);
    private KbScanFailure failure(String code, Integer exit, boolean timeout, List<JsonNode> records, boolean retry) {
        when(context.task()).thenReturn(new TaskView(task, project, RvPortTaskTypes.KB_SCAN, TaskStatus.RUNNING, 15, null, null, null, null, null, null, 1800, null, null, 2));
        when(context.attemptId()).thenReturn(attempt);
        return KbScanFailure.create(code, "SCAN", context, run, null, exit, timeout, 100, 2048, 1800, records, "AVAILABLE", false, false, retry);
    }
    @Test void typedClassificationKeepsExitAndTimerFactsSeparate() throws Exception {
        var codes = Map.of("pipeline.memory-budget-exceeded", "ANALYSIS_MEMORY_BUDGET_EXCEEDED", "input-invalid", "KB_SCAN_INPUT_INVALID",
                "rules-invalid", "KB_SCAN_RULES_INVALID", "output-write-failed", "KB_SCAN_RESULT_INVALID", "internal-error", "ANALYSIS_PROCESS_FAILED");
        for (var entry : codes.entrySet()) {
            var row = mapper.readTree("{\"severity\":\"FATAL\",\"code\":\"" + entry.getKey() + "\",\"stage\":\"frontend\",\"exceptionType\":\"MemoryError\",\"processedFiles\":3,\"totalFiles\":1000}");
            var result = failure(null, 2, false, List.of(row), false);
            assertThat(result.errorCode()).isEqualTo(entry.getValue());
            assertThat(result.diagnostics()).containsEntry("attemptNumber", 3).containsEntry("attemptId", attempt)
                    .containsEntry("taskId", task).containsEntry("sourceRevisionId", source).containsEntry("processedFiles", 3L)
                    .containsEntry("totalFiles", 1000L).containsEntry("toolStage", "frontend").containsEntry("exceptionType", "MemoryError");
            assertThat(result.diagnostics().get("message_en")).isNotNull();
        }
        assertThat(failure(null, 124, false, List.of(), false).errorCode()).isEqualTo("ANALYSIS_PROCESS_FAILED");
        assertThat(failure(null, 137, false, List.of(), false).errorCode()).isEqualTo("ANALYSIS_PROCESS_TERMINATED");
        assertThat(failure(null, null, false, List.of(), false).errorCode()).isEqualTo("ANALYSIS_PROCESS_FAILED");
        var timeout = failure(null, 137, true, List.of(), false);
        assertThat(timeout.errorCode()).isEqualTo("KB_SCAN_TIMEOUT");
        assertThat(timeout.diagnostics()).containsEntry("exitCode",137).containsEntry("timedOut",true);
    }
    @Test void arbitraryPayloadsCannotEscapeWhiteListAndUnknownMemoryIsNotZero() throws Exception {
        var bad = mapper.readTree("{\"severity\":\"FATAL\",\"code\":\"secret\",\"stage\":\"/host/secret\",\"message\":\"password=secret\",\"exceptionType\":\"secret\",\"processedFiles\":-1,\"totalFiles\":1.5,\"memory\":{\"applied\":\"true\",\"effectiveAddressSpaceLimitBytes\":999999999999999999999999999}}");
        var result = failure(null, 2, false, List.of(bad), false);
        assertThat(mapper.writeValueAsString(result.diagnostics())).doesNotContain("secret", "/host", "password");
        assertThat(result.diagnostics()).doesNotContainKeys("memoryLimitApplied", "effectiveAddressSpaceLimitBytes", "processedFiles", "totalFiles", "exceptionType");
        var memory = mapper.readTree("{\"memory\":{\"applied\":false,\"effectiveAddressSpaceLimitBytes\":1024}}");
        assertThat(failure(null, 2, false, List.of(memory), false).diagnostics()).containsEntry("memoryLimitApplied",false).containsEntry("effectiveAddressSpaceLimitBytes",1024L);
        for(String path:List.of("x".repeat(513),"/host/private","../private","https://secret@host","src/a.cpp")) {
            var row=mapper.createObjectNode().put("severity","FATAL").put("lastObservedFile",path)
                    .put("truncated",true).put("diagnosticIncomplete",true);
            var data=failure(null,2,false,List.of(row),false).diagnostics();
            assertThat(data.containsKey("lastObservedFile")).isEqualTo(path.equals("src/a.cpp"));
            assertThat(data).containsEntry("outputTruncated",true).containsEntry("diagnosticIncomplete",true);
        }
        var plan=new cn.rvport.backend.analysis.AnalysisInputPlan(1,project,source,"a".repeat(64),"KB","1","p1",
                cn.rvport.backend.analysis.AnalysisInputPlan.Identity.of("c","x86","riscv64",Map.of(),List.of(),"b".repeat(64)),
                cn.rvport.backend.analysis.AnalysisInputPlan.InputOrigin.SOURCE_DISCOVERY,null,List.of(),List.of(),List.of(),null);
        var bound=new KbScanView(run.id(),project,task,source,null,Map.of(),TaskStatus.RUNNING,Map.of(),null,null,new KbExecutionContext(null,null,null,plan));
        var pinned=KbScanFailure.create(null,"SCAN",context,bound,null,2,false,1,2048,1800,List.of(),"UNAVAILABLE",false,false,false);
        assertThat(pinned.diagnostics()).containsEntry("sourceDigest",plan.sourceDigest()).containsEntry("inputDigest",plan.originalInputDigest()).containsEntry("ruleVersion","b".repeat(64));
    }
    @Test void eachPhaseHasSafeBilingualMessageAndKbRetryDoesNotAlterOtherTasks() {
        for (String code : List.of("KB_SCAN_START_FAILED", "KB_SCAN_RESULT_MISSING", "KB_SCAN_RESULT_TOO_LARGE", "KB_SCAN_RESULT_IMPORT_FAILED", "UNKNOWN")) {
            var failure = failure(code, null, false, List.of(), false);
            assertThat(failure.diagnostics()).containsEntry("resultAvailable",false).containsEntry("retryDecisionReason","PENDING");
            assertThat(failure.diagnostics().get("suggestion_en")).isNotNull();
            assertThat(new TaskRetryPolicy().shouldRetry(code, failure)).isFalse();
            failure.diagnostics().put("reasonCode","changed");
            assertThat(failure.diagnostics()).containsEntry("reasonCode",code);
        }
        assertThat(new TaskRetryPolicy().shouldRetry("KB_SCAN_RESULT_IMPORT_FAILED", failure("KB_SCAN_RESULT_IMPORT_FAILED", 0, false, List.of(), true))).isTrue();
        assertThat(new TaskRetryPolicy().shouldRetry("HANDLER_FAILED", new RuntimeException())).isTrue();
    }
}
