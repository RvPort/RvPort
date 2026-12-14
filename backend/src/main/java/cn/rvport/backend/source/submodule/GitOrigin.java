package cn.rvport.backend.source.submodule;

import cn.rvport.backend.source.baseline.SourceWorkspace;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 不可变来源事实；实际修复提交由 revision.gitCommit 表达。 */
public record GitOrigin(UUID manifestId, String strategyVersion, String repositoryUrl, String requestedRef,
        String upstreamCommit, String importedManagedCommit, String expandedTree, String sourceFingerprint,
        List<Module> submodules) {
    public record Module(String relativePath, String parentPath, String repositoryUrl, String commit) {
        public Module {
            SubmodulePath.require(relativePath);
            if (!parentPath.isEmpty()) SubmodulePath.require(parentPath);
            if (!parentPath.isEmpty() && !relativePath.startsWith(parentPath + "/")) throw invalid();
            repositoryUrl = SubmoduleUrl.normalize(repositoryUrl);
            SourceWorkspace.requireCommit(commit);
        }
    }

    public GitOrigin {
        Objects.requireNonNull(manifestId);
        if (!"flatten-v1".equals(strategyVersion)) throw invalid();
        repositoryUrl = SubmoduleUrl.normalize(repositoryUrl);
        SourceWorkspace.requireCommit(upstreamCommit);
        SourceWorkspace.requireCommit(importedManagedCommit);
        SourceWorkspace.requireCommit(expandedTree);
        if (requestedRef != null && requestedRef.length() > 4096) throw invalid();
        submodules = submodules.stream().sorted(Comparator.comparing(Module::relativePath)).toList();
        if (submodules.size() > 128 || submodules.stream().map(Module::relativePath).distinct().count() != submodules.size()) throw invalid();
        long size=repositoryUrl.getBytes(StandardCharsets.UTF_8).length;
        for(Module module:submodules) {
            String parent=submodules.stream().map(Module::relativePath).filter(p -> module.relativePath().startsWith(p+"/"))
                    .max(Comparator.comparingInt(String::length)).orElse("");
            if(!parent.equals(module.parentPath()))throw invalid();
            size+=module.relativePath().getBytes(StandardCharsets.UTF_8).length+module.parentPath().getBytes(StandardCharsets.UTF_8).length
                    +module.repositoryUrl().getBytes(StandardCharsets.UTF_8).length+module.commit().length();
        }
        if(size>1024*1024)throw invalid();
        String fingerprint = fingerprint(repositoryUrl, upstreamCommit, submodules);
        if (sourceFingerprint != null && !sourceFingerprint.equals(fingerprint)) throw invalid();
        sourceFingerprint = fingerprint;
    }

    public GitOrigin published(String commit, String tree) {
        if (!expandedTree.equals(tree)) throw invalid();
        return new GitOrigin(manifestId, strategyVersion, repositoryUrl, requestedRef, upstreamCommit,
                commit, tree, sourceFingerprint, submodules);
    }

    private static String fingerprint(String url, String commit, List<Module> modules) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : List.of("flatten-v1", url, commit)) add(digest, value);
            for (Module module : modules) {
                for (String value : List.of(module.relativePath(), module.parentPath(), module.repositoryUrl(), module.commit())) add(digest, value);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void add(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8)); digest.update((byte) 0);
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("SOURCE_GIT_ORIGIN_INVALID"); }
}
