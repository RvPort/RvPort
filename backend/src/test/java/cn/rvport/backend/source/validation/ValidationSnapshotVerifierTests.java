package cn.rvport.backend.source.validation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import cn.rvport.backend.source.baseline.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ValidationSnapshotVerifierTests {
    @TempDir Path root;
    @Test void verifiesActualGitBytesAndModesAndRejectsChangedOrExtraFiles() throws Exception {
        var git=new ManagedSourceGit(new ManagedGitProcess());var workspaces=mock(SourceWorkspaceRepository.class);
        var verifier=new ValidationSnapshotVerifier(workspaces,git);
        Path repo=root.resolve("managed.git"),source=Files.createDirectory(root.resolve("source"));
        git.initialize(repo);Files.writeString(source.resolve("main.c"),"BEFORE\n");
        Files.createDirectories(source.resolve("vendor/nested"));Files.writeString(source.resolve("vendor/nested/dep.h"),"DEPENDENCY_BEFORE\n");
        Files.writeString(source.resolve("test.sh"),"#!/bin/sh\necho AFTER\n");
        Files.setPosixFilePermissions(source.resolve("test.sh"),PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.createSymbolicLink(source.resolve("alias"),Path.of("main.c"));
        Files.createSymbolicLink(source.resolve("back"),Path.of("."));
        var commit=git.prepare(repo,source,null,"initial");var project=UUID.randomUUID();var revision=UUID.randomUUID();
        var workspace=new SourceWorkspace(project,"ARCHIVE",commit.commit(),commit.commit(),commit.commit(),revision,revision,
                SourceWorkspace.State.READY,1,1,0,repo.toString());
        when(workspaces.find(project)).thenReturn(Optional.of(workspace));
        var snapshot=new ValidationSourceSnapshot(project,revision,commit.commit(),commit.tree(),"BASELINE",null,null,null,
                "identity",ValidationSourceSnapshot.Mode.CURRENT,1,List.of());
        Path fixed=root.resolve("fixed");git.materialize(repo,commit.commit(),fixed);verifier.verify(snapshot,fixed);
        Path nested=fixed.resolve("vendor/nested");
        Path moved=Files.move(nested,root.resolve("moved"));
        Files.createSymbolicLink(nested,moved);
        assertThatThrownBy(()->verifier.verify(snapshot,fixed)).hasMessageContaining("发布");
        Files.delete(nested);
        Files.move(moved,nested);
        Path alias=fixed.resolve("alias");
        Files.delete(alias);
        assertThatThrownBy(()->verifier.verify(snapshot,fixed)).hasMessageContaining("发布");
        Files.createSymbolicLink(alias,Path.of("./main.c"));
        assertThatThrownBy(()->verifier.verify(snapshot,fixed)).hasMessageContaining("发布");
        Files.delete(alias);Files.writeString(alias,"main.c");
        assertThatThrownBy(()->verifier.verify(snapshot,fixed)).hasMessageContaining("发布");
        Files.delete(alias);Files.createSymbolicLink(alias,Path.of("main.c"));
        Files.writeString(fixed.resolve("vendor/nested/dep.h"),"DEPENDENCY_AFTER\n");
        assertThatThrownBy(()->verifier.verify(snapshot,fixed)).hasMessageContaining("发布");
        Files.writeString(fixed.resolve("vendor/nested/dep.h"),"DEPENDENCY_BEFORE\n");verifier.verify(snapshot,fixed);
        Files.writeString(fixed.resolve("main.c"),"AFTER\n");assertThatThrownBy(()->verifier.verify(snapshot,fixed)).hasMessageContaining("发布");
        Files.writeString(fixed.resolve("main.c"),"BEFORE\n");verifier.verify(snapshot,fixed);
        Files.writeString(fixed.resolve("extra"),"unexpected");assertThatThrownBy(()->verifier.verify(snapshot,fixed)).hasMessageContaining("发布");
        Files.delete(fixed.resolve("extra"));Files.setPosixFilePermissions(fixed.resolve("test.sh"),PosixFilePermissions.fromString("rw-r--r--"));
        assertThatThrownBy(()->verifier.verify(snapshot,fixed)).hasMessageContaining("发布");
        Files.delete(fixed.resolve("test.sh"));Files.createSymbolicLink(fixed.resolve("test.sh"),source.resolve("test.sh"));
        assertThatThrownBy(()->verifier.verify(snapshot,fixed)).hasMessageContaining("发布");
        Path linked=root.resolve("linked");Files.createSymbolicLink(linked,fixed);
        assertThatThrownBy(()->verifier.verify(snapshot,linked)).hasMessageContaining("发布");
    }
    @Test void rejectsWrongTreeAndMissingProjectBeforeReadingUntrustedFiles() throws Exception {
        var workspaces=mock(SourceWorkspaceRepository.class);var git=mock(ManagedSourceGit.class);
        var verifier=new ValidationSnapshotVerifier(workspaces,git);UUID project=UUID.randomUUID(),revision=UUID.randomUUID();
        String commit="a".repeat(40);
        var snapshot=new ValidationSourceSnapshot(project,revision,commit,"b".repeat(40),"BASELINE",null,null,null,"identity",
                ValidationSourceSnapshot.Mode.CURRENT,1,List.of());
        assertThatThrownBy(()->verifier.verify(snapshot,root)).hasMessageContaining("发布");verifyNoInteractions(git);
        when(workspaces.find(project)).thenReturn(Optional.of(new SourceWorkspace(project,"GIT",commit,commit,commit,revision,revision,
                SourceWorkspace.State.READY,1,1,0,"/repository")));
        when(git.tree(any(),eq(commit))).thenReturn("c".repeat(40));
        assertThatThrownBy(()->verifier.verify(snapshot,root)).hasMessageContaining("发布");verify(git,never()).entries(any(),any());
    }
}
