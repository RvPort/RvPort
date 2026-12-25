package cn.rvport.backend.source.validation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.automatedtest.AutomatedTestInput;
import cn.rvport.backend.automatedtest.TestBatchRole;
import cn.rvport.backend.buildvalidation.*;
import cn.rvport.backend.task.*;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;

class ValidationTestRuntimeTests {
    final UUID project=UUID.randomUUID(),revision=UUID.randomUUID(),env=UUID.randomUUID(),build=UUID.randomUUID(),batch=UUID.randomUUID(),
            task=UUID.randomUUID(),deployment=UUID.randomUUID(),attempt=UUID.randomUUID();
    final ObjectMapper mapper=new ObjectMapper();
    final ValidationSourceSnapshot snapshot=new ValidationSourceSnapshot(project,revision,"commit","tree","MANUAL_REPAIR",UUID.randomUUID(),null,null,
            "a".repeat(64),ValidationSourceSnapshot.Mode.CURRENT,3,List.of(new ValidationSourceSnapshot.Environment(env,"SOURCE",2)));
    final BuildValidationRepository builds=mock(BuildValidationRepository.class);
    final ValidationDeploymentRepository deployments=mock(ValidationDeploymentRepository.class);
    final ValidationTestRuntime runtime=new ValidationTestRuntime(builds,deployments,mapper);
    BuildValidationRunView build(Map<String,Object> facts) {
        return new BuildValidationRunView(build,project,UUID.randomUUID(),revision,env,BuildValidationScope.BOTH,deployment,3L,null,"sha","make",
                "/work/build",60,0,TaskStatus.SUCCEEDED,null,null,null,null,null,null,null,Map.of(),facts);
    }
    Map<String,Object> facts() { return Map.of("validationSource",mapper.convertValue(snapshot,Map.class),"buildBatchId",batch.toString()); }
    AutomatedTestInput input() {
        return new AutomatedTestInput(project,null,build,revision,env,3L,UUID.randomUUID(),TestBatchRole.SOURCE,"./test","/work/build",60,Map.of(),List.of(),
                UUID.randomUUID(),"/work/build",snapshot,batch,deployment);
    }
    TaskExecutionContext context() {
        var context=mock(TaskExecutionContext.class,CALLS_REAL_METHODS);
        when(context.task()).thenReturn(new TaskView(task,project,"AUTOMATED_TEST",TaskStatus.RUNNING,0,null,project,null,null,null,null,60,null,null,0));
        doReturn(attempt).when(context).attemptId();return context;
    }
    <T> T change(T value,String key,Object replacement,Class<T> type) {
        var data=mapper.convertValue(value,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
        data.put(key,replacement);return mapper.convertValue(data,type);
    }
    @Test void acquiresOnlyTheSuccessfulBuildAndReleasesTheExactAttempt() {
        when(builds.findById(build)).thenReturn(Optional.of(build(facts())));
        var context=context();var input=input();runtime.acquire(input,context);runtime.release(input,context);
        verify(deployments).requireBinding(deployment,build,snapshot.sourceIdentity());verify(deployments).acquire(build,task,attempt,240);
        verify(deployments).release(build,task,attempt);
        runtime.acquire(change(input,"timeoutSeconds",null,AutomatedTestInput.class),context);
        verify(deployments).acquire(build,task,attempt,3780);
        runtime.acquire(change(input,"timeoutSeconds",100000,AutomatedTestInput.class),context);
        verify(deployments).acquire(build,task,attempt,100180);
    }
    @Test void rejectsEveryFrozenBuildAndInputMismatchBeforeArtifactUse() {
        var valid=build(facts());var input=input();var context=context();
        when(builds.findById(build)).thenReturn(Optional.empty());
        assertThatThrownBy(()->runtime.acquire(input,context)).extracting("code").isEqualTo("BUILD_VALIDATION_IDENTITY_UNAVAILABLE");
        for(String field:List.of("projectId","sourceRevisionId","environmentConfigVersion","buildScope")) {
            Object replacement=field.equals("environmentConfigVersion")?4:field.equals("buildScope")?"SOURCE_ONLY":UUID.randomUUID();
            when(builds.findById(build)).thenReturn(Optional.of(change(valid,field,replacement,BuildValidationRunView.class)));
            assertThatThrownBy(()->runtime.acquire(input,context)).as(field).extracting("code").isEqualTo("BUILD_VALIDATION_IDENTITY_UNAVAILABLE");
        }
        when(builds.findById(build)).thenReturn(Optional.of(change(valid,"status","FAILED",BuildValidationRunView.class)));
        assertThatThrownBy(()->runtime.acquire(input,context)).hasMessageContaining("身份");
        when(builds.findById(build)).thenReturn(Optional.of(valid));
        for(String field:List.of("environmentId","sourceDeploymentId","buildBatchId","buildRoot","validationSource")) {
            Object replacement=field.equals("buildRoot")?"/other":field.equals("validationSource")?null:UUID.randomUUID();
            assertThatThrownBy(()->runtime.acquire(change(input,field,replacement,AutomatedTestInput.class),context)).as(field).hasMessageContaining("身份");
        }
        var foreign=context();when(foreign.task()).thenReturn(new TaskView(task,UUID.randomUUID(),"AUTOMATED_TEST",TaskStatus.RUNNING,0,null,project,null,null,null,null,60,null,null,0));
        assertThatThrownBy(()->runtime.acquire(input,foreign)).hasMessageContaining("身份");
        assertThatThrownBy(()->runtime.acquire(change(input,"workingDirectory","/outside",AutomatedTestInput.class),context))
                .extracting("code").isEqualTo("TEST_WORKING_DIRECTORY_INVALID");
        verifyNoInteractions(deployments);
    }
    @Test void legacyMalformedAndHistoryIdentityAreNeverPromotedToCurrent() {
        assertThat(ValidationRunIdentity.current(null,snapshot)).isFalse();
        assertThat(ValidationRunIdentity.current(build(facts()),null)).isFalse();
        assertThat(ValidationRunIdentity.current(build(Map.of()),snapshot)).isFalse();
        assertThat(ValidationRunIdentity.current(build(facts()),snapshot)).isTrue();
        for(Map<String,Object> facts:List.of(Map.<String,Object>of(),Map.<String,Object>of("validationSource","bad"),
                Map.<String,Object>of("validationSource",mapper.convertValue(snapshot,Map.class),"buildBatchId","bad")))
            assertThatThrownBy(()->ValidationRunIdentity.require(build(facts),mapper)).hasMessageContaining("身份");
        for(String field:List.of("mode","sourceIdentity")) {
            var data=mapper.convertValue(snapshot,Map.class);data.put(field,null);
            assertThatThrownBy(()->ValidationRunIdentity.require(build(Map.of("validationSource",data,"buildBatchId",batch.toString())),mapper)).hasMessageContaining("身份");
        }
        var data=mapper.convertValue(snapshot,Map.class);data.put("mode","HISTORY");
        assertThat(ValidationRunIdentity.current(build(Map.of("validationSource",data)),snapshot)).isFalse();
        data.put("mode","CURRENT");data.put("sourceIdentity","b".repeat(64));
        assertThat(ValidationRunIdentity.current(build(Map.of("validationSource",data)),snapshot)).isFalse();
        assertThat(ValidationRunIdentity.current(change(build(facts()),"environmentConfigVersion",4,BuildValidationRunView.class),snapshot)).isFalse();
    }
    @Test void shellGuardsRejectMissingEscapedAndMismatchedDirectories(@TempDir Path temp) throws Exception {
        Path root=Files.createDirectory(temp.resolve("build")),outside=Files.createDirectory(temp.resolve("outside"));
        Files.createSymbolicLink(root.resolve("escape"),outside);Files.createDirectory(root.resolve("tests"));
        assertThat(shell(ValidationPaths.guard(root.toString(),root.resolve("tests").toString()))).isZero();
        assertThat(shell(ValidationPaths.guard(root.toString(),root.resolve("missing").toString()))).isEqualTo(126);
        assertThat(shell(ValidationPaths.guard(root.toString(),root.resolve("escape").toString()))).isEqualTo(126);
        Path alias=temp.resolve("alias");Files.createSymbolicLink(alias,root);
        assertThat(shell(ValidationPaths.guard(alias.toString(),alias.toString()))).isEqualTo(126);
        var input=change(change(input(),"buildRoot",root.toString(),AutomatedTestInput.class),"workingDirectory",root.toString(),AutomatedTestInput.class);
        assertThat(shell(runtime.guard(input,root.toString()))).isEqualTo(126);
        Files.writeString(root.resolve(".rvport-validation-marker"),project+"/"+build+"/"+snapshot.sourceIdentity()+"/"+env+"/3\n");
        assertThat(shell(runtime.guard(input,root.toString()))).isZero();
        Path marker=root.resolve(".rvport-validation-marker");
        Files.move(marker,outside.resolve("same"));
        Files.createSymbolicLink(marker,outside.resolve("same"));
        assertThat(shell(runtime.guard(input,root.toString()))).isEqualTo(126);
    }
    int shell(String script) throws Exception {
        var process=new ProcessBuilder("sh","-c",script).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();return process.waitFor();
    }
}
