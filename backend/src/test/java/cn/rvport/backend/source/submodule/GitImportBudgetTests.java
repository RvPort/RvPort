package cn.rvport.backend.source.submodule;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.worker.*;
import cn.rvport.backend.worker.TaskRetryPolicy;
import java.nio.file.*;
import java.time.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitImportBudgetTests {
    @TempDir Path root;
    @Test void vanishedGitLockIsIgnoredButOtherReadErrorsAndActualBytesRemainEnforced()throws Exception {
        var visitor=new GitImportBudget.CacheVisitor(3);
        assertThat(visitor.visitFileFailed(root.resolve("index.lock"),new NoSuchFileException("index.lock"))).isEqualTo(FileVisitResult.CONTINUE);
        var denied=new AccessDeniedException("pack");
        assertThatThrownBy(()->visitor.visitFileFailed(root,denied)).isSameAs(denied);
        Path file=Files.writeString(root.resolve("content"),"four");
        assertThatThrownBy(()->visitor.visitFile(file,Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class)))
                .isInstanceOfSatisfying(SubmoduleFailure.class,ex->assertThat(ex.details()).containsEntry("reason","CACHE_BYTES"));
        var unlimited=new GitImportBudget.CacheVisitor(100);
        assertThat(unlimited.visitFile(root,Files.readAttributes(root,java.nio.file.attribute.BasicFileAttributes.class))).isEqualTo(FileVisitResult.CONTINUE);
    }
    @Test void backgroundMonitorUsesLocalCancellationWithoutDatabaseFencing()throws Exception {
        var context=mock(TaskExecutionContext.class);
        try(var budget=new GitImportBudget(root.resolve("not-yet-created"),100,Instant.now().plusSeconds(30),context)) {
            budget.inspect();verify(context,never()).throwIfCancellationRequested();
            doReturn(true).when(context).isCancellationRequested();budget.inspect();
            assertThatThrownBy(budget::check).isInstanceOf(TaskCancelledException.class);
            verify(context).throwIfCancellationRequested();
        }
    }
    @Test void diskLimitKillsRegisteredProcessAndCannotPublishAfterLimit()throws Exception {
        var context=mock(TaskExecutionContext.class);var process=mock(Process.class);
        when(process.isAlive()).thenReturn(true);when(process.descendants()).thenAnswer(call->Stream.empty());
        try(var budget=new GitImportBudget(root,100,Instant.now().plusSeconds(30),context)) {
            budget.register(process);verify(context).registerLocalProcess(process,Duration.ofSeconds(2));
            Files.write(root.resolve("large"),new byte[101]);budget.inspect();
            assertThatThrownBy(budget::check).isInstanceOf(SubmoduleFailure.class);
            verify(process,atLeastOnce()).destroyForcibly();
        }
    }
    @Test void deadlineAndCancellationRejectLateProcessesAndCleanupOnlyCandidate()throws Exception {
        var context=mock(TaskExecutionContext.class);var process=mock(Process.class);
        when(process.isAlive()).thenReturn(true);when(process.descendants()).thenAnswer(call->Stream.empty());
        try(var budget=new GitImportBudget(root,100,Instant.now().minusSeconds(1),context)) {
            assertThatThrownBy(()->budget.register(process)).isInstanceOf(SubmoduleFailure.class);
            verify(process,atLeastOnce()).destroyForcibly();
        }
        doThrow(new TaskCancelledException("cancelled")).when(context).throwIfCancellationRequested();
        try(var budget=new GitImportBudget(root.resolve("absent"),100,Instant.now().plusSeconds(30),context)) {
            assertThatThrownBy(budget::check).isInstanceOf(TaskCancelledException.class);
        }
        Path candidate=Files.createDirectory(root.resolve("candidate")), retained=Files.writeString(root.resolve("retained"),"safe");
        Files.createSymbolicLink(candidate.resolve("link"),retained);ImportFiles.discard(candidate);
        assertThat(candidate).doesNotExist();assertThat(Files.readString(retained)).isEqualTo("safe");
        ImportFiles.discard(candidate);ImportFiles.discard(null);
    }
    @Test void deterministicFailuresDoNotRetryButNetworkFailuresCanUseExistingBoundedPolicy() {
        var policy=new TaskRetryPolicy();
        var network=new SubmoduleFailure("SOURCE_SUBMODULE_FETCH_FAILED","SUBMODULE_FETCH","lib",null,"NETWORK_TRANSIENT",true);
        var unknown=new SubmoduleFailure("SOURCE_SUBMODULE_FETCH_FAILED","SUBMODULE_FETCH","lib",null,"UNKNOWN",false);
        assertThat(policy.shouldRetry(network.errorCode(),network)).isTrue();
        assertThat(policy.shouldRetry(unknown.errorCode(),unknown)).isFalse();
        assertThat(policy.shouldRetry("SOURCE_IMPORT_DIVERGED")).isFalse();
        assertThat(network.details()).containsKeys("message","messageEn","retryable");
        assertThatThrownBy(()->network.details().put("secret","x")).isInstanceOf(UnsupportedOperationException.class);
    }
    @Test void objectProcessesUseSameAttemptScopeAndScopeIsRestoredOnClose()throws Exception {
        var context=mock(TaskExecutionContext.class);var git=new cn.rvport.backend.source.baseline.ManagedGitProcess();
        try(var outer=new GitImportBudget(root,1000000,Instant.now().plusSeconds(10),context)) {
            try(var inner=new GitImportBudget(root,1000000,Instant.now().plusSeconds(10),context)) {
                assertThat(new String(git.run(null,null,4096,"--version"))).contains("git version");
            }
            git.run(null,null,4096,"--version");
        }
        verify(context,times(2)).registerLocalProcess(any(),eq(Duration.ofSeconds(2)));
        clearInvocations(context);git.run(null,null,4096,"--version");verifyNoInteractions(context);
    }
}
